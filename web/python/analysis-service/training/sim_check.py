#!/usr/bin/env python3
"""시뮬레이션에서 소화기 인식 모델(fire_v1)을 끝까지 시험한다(Windows·WSL 어디서든, 스택이 떠 있어야 함).

    python web/python/analysis-service/training/sim_check.py            # 규칙 준비 → P1 을 두 번 점검(있음 · 없음) → 판독 결과 출력
    python web/python/analysis-service/training/sim_check.py --setup    # 규칙만 준비

월드(ros/sim/src/worlds/world_spec.py)의 P1(생산동 서쪽 벽)에 실제 현장에서 찍은 소화기 사진 판이 걸려 있다.
시뮬레이션 도구(target.sh extinguisher restore · remove)로 사진을 바꿔 가며 두 번 점검한다.
    소화기 있음 사진  → 기대: IN_REGION(정상)
    받침만 있음 사진  → 기대: MISSING(경고)
끝나면 사진을 다시 무작위(target.sh extinguisher random)로 돌린다.
지점은 DB 마이그레이션이 만든다. 지점에 켜진 소화기 규칙이 없으면 관리자 API 로 만든다(관리자 화면에서도 보이고 고칠 수 있다).
"""
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[4] / 'scripts'))
from e2e_test import ENV, SIM_ROBOT_CODE, Client, connected_sim_robot   # noqa: E402

ROOT = Path(__file__).resolve().parents[4]
POINTS = {   # world_spec.POINTS 와 같은 값
    'P1': {'name': '소화기 앞', 'x': 3.95, 'y': 3.9, 'yawDeg': 180},
}
CASES = [('restore', 'IN_REGION'), ('remove', 'MISSING')]   # target.sh extinguisher <상태> → 기대 값
RULE = {
    'name': '소화기 제자리(인식 모델)',
    'kind': 'OBJECT',
    'params': {'detector': 'model', 'model': 'fire_v1', 'className': 'fire_extinguisher', 'expect': 'PRESENT',
               'label': '소화기', 'minConfidence': 0.4},
    'regions': {},
    'grading': {'type': 'map', 'map': {'IN_REGION': 'NORMAL', 'OUT_OF_REGION': 'WARNING', 'MISSING': 'WARNING'},
                'default': 'UNKNOWN'},
    'enabled': True,
}


def login(user, pw):
    c = Client()
    s, _ = c.post('/api/auth/login', {'loginId': user, 'password': pw})
    if s != 200:
        sys.exit(f'로그인 실패 {user} ({s})')
    return c


def setup(admin):
    s, pts = admin.get('/api/admin/points')
    by_code = {p['code']: p for p in pts if p.get('map') == 'sim'}
    ids = {}
    for code, p in POINTS.items():
        if code not in by_code:
            s, d = admin.post('/api/admin/points', {'code': code, 'map': 'sim', 'name': p['name'], 'description': '소화기 모델 시험용 사진 판',
                                                    'x': p['x'], 'y': p['y'], 'yawDeg': p['yawDeg']})
            if s not in (200, 201):
                sys.exit(f'지점 {code} 만들기 실패 ({s}): {d}')
            print(f'지점 {code} 만듦')
            by_code[code] = d
        ids[code] = by_code[code]['point_id']
        s, rules = admin.get(f"/api/points/{ids[code]}/rules")
        if s == 200 and any(r.get('enabled') and r.get('kind') == 'OBJECT' and (r.get('params') or {}).get('detector') == 'model'
                            for r in rules):
            continue
        s, d = admin.post(f"/api/admin/points/{ids[code]}/rules", RULE)
        if s not in (200, 201):
            sys.exit(f'규칙 만들기 실패 {code} ({s}): {d}')
        print(f'{code} 규칙 만듦')
    return ids


def main():
    admin = login(ENV.get('INITIAL_ADMIN_LOGIN', 'admin'), ENV.get('INITIAL_ADMIN_PASSWORD', 'Admin1234!'))
    ids = setup(admin)
    if '--setup' in sys.argv:
        return
    user = login('user1', 'User1234!')
    robot = connected_sim_robot(user)
    if robot is None:
        sys.exit(f'사용 가능한 시뮬레이션 로봇 {SIM_ROBOT_CODE}이 없습니다')
    rid = robot['robotId']
    ok = True
    try:
        for state, exp in CASES:
            subprocess.run(['docker', 'compose', 'exec', '-T', 'sim', '/sim/tools/target.sh', 'extinguisher', state],
                           cwd=ROOT, capture_output=True, check=True)
            ok &= inspect_once(user, admin, rid, ids['P1'], state, exp)
    finally:
        subprocess.run(['docker', 'compose', 'exec', '-T', 'sim', '/sim/tools/target.sh', 'extinguisher', 'random'],
                       cwd=ROOT, capture_output=True)
    sys.exit(0 if ok else 1)


def inspect_once(user, admin, rid, pid, state, exp):
    s, t = user.post('/api/inspections', {'robotId': rid, 'pointIds': [pid], 'note': f'소화기 모델 시험({state})'})
    if s != 201:
        sys.exit(f'점검 시작 실패 ({s}): {t}')
    tid = t['task_id']
    print(f'점검 #{tid} 시작 (P1, 사진 {state})')
    end = time.time() + 600
    while time.time() < end:
        s, d = user.get(f'/api/inspections/{tid}')
        if d.get('status') in ('COMPLETED', 'FAILED', 'CANCELLED', 'INTERRUPTED'):
            break
        time.sleep(5)
    print('점검 상태:', d.get('status'))
    ok = True
    for ob in d.get('observations') or []:
        oid = ob.get('id') or ob.get('observation_id')
        code = ob.get('code') or ob.get('point_code')
        if ob.get('status') != 'CAPTURED':
            print(f"  ✗ {code}: 촬영하지 못함 ({ob.get('reason')})")
            ok = False
            continue
        res = []
        for _ in range(30):                      # 판독은 사진이 올라온 뒤 따로 돈다 → 결과가 올 때까지 기다림
            s, res = admin.get(f'/api/observations/{oid}/results')
            if s == 200 and res:
                break
            time.sleep(3)
        print(f'  사진: http://localhost/api/observations/{oid}/image (관리자 로그인 필요)')
        for r in res if s == 200 else []:
            value = r.get('value') if r.get('value') is not None else r.get('valueLabel', r.get('value_label'))
            mark = '✓' if value == exp else '✗'
            ok &= value == exp
            print(f"  {mark} {code}: {value} / {r.get('grade')} (기대 {exp}) 신뢰도 {r.get('confidence')} — {r.get('reason')}")
    return ok


if __name__ == '__main__':
    main()
