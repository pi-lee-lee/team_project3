import { useEffect, useMemo, useState } from 'react';
import type { LaunchResult, LaunchShot } from '../../api/types';
import { EstopNotice } from '../../EstopNotice';
import { ErrorBox, fmtTime, useAction, useApi, useAuth, usePoll } from '../../util';
import { Icon } from '../../Icon';
import { Group, Page, Picker, Segmented } from '../../ui';
import { CameraView } from '../user/Monitor';
import '../user/user.css';
import './launch.css';

/** 카메라(IMX219) 화각. 사진 위 거리(비율)를 앞 거리에서의 cm 로 바꿀 때 쓴다(대략값) */
const HFOV = 62.2;
const VFOV = 48.8;

const RESULTS: [LaunchResult, string][] = [
  ['HIT', '맞음'], ['SHORT', '짧음'], ['LONG', '김'], ['LEFT', '왼쪽'], ['RIGHT', '오른쪽'], ['UNSEEN', '안 보임'],
];
const RESULT_LABEL = Object.fromEntries(RESULTS) as Record<LaunchResult, string>;
type PickMode = 'target' | 'hit';
type Pt = { x: number; y: number } | null;

/** 사진 위 두 점의 차이(오른쪽 + · 위 +)를 앞 거리 기준 cm 로 */
function offsetCm(s: Pick<LaunchShot, 'target_x' | 'target_y' | 'hit_x' | 'hit_y' | 'front_m'>) {
  if (s.target_x == null || s.target_y == null || s.hit_x == null || s.hit_y == null || s.front_m == null) return null;
  const w = 2 * s.front_m * Math.tan((HFOV / 2) * Math.PI / 180) * 100;
  const h = 2 * s.front_m * Math.tan((VFOV / 2) * Math.PI / 180) * 100;
  return { dx: (s.hit_x - s.target_x) * w, dy: (s.target_y - s.hit_y) * h };
}
const cm = (v: number) => `${v >= 0 ? '+' : ''}${v.toFixed(0)}`;

/** 관리자 "투척 보정": 제어권을 얻어 방향키로 자리를 잡고 한 발씩 쏜 뒤, 쏜 뒤 사진에 목표 · 맞은 곳을 찍어 기록한다 */
export default function LaunchTest() {
  const api = useApi();
  const { me } = useAuth();
  const robots = usePoll(() => api.robots(), 0);
  const [robotId, setRobotId] = useState<number | null>(null);
  useEffect(() => {
    if (robotId === null && robots.data?.length) {
      const enabled = robots.data.filter((r) => r.enabled);
      setRobotId((enabled.find((r) => r.code === 'waffle-pi') ?? enabled.find((r) => r.connected) ?? enabled[0])?.robotId ?? null);
    }
  }, [robots.data, robotId]);

  const st = usePoll(() => (robotId ? api.robotStatus(robotId) : Promise.resolve(null)), 1000, [robotId]);
  const shots = usePoll(() => (robotId ? api.launchShots(robotId) : Promise.resolve([] as LaunchShot[])), 1500, [robotId]);
  const act = useAction();
  const s = st.data && st.data.robotId === robotId ? st.data : null;
  const iHold = !s?.estop && !!s?.control && s.control.kind === 'USER' && s.control.userId === me?.userId;
  const canAcquire = !s?.estop && !!s?.connected && (!s?.control || iHold);
  const acquire = () => act.run(async () => { await api.acquireControl(robotId!); await st.reload(); });

  const [armed, setArmed] = useState(false);       // 발사는 두 번 눌러야 나간다
  useEffect(() => {
    if (s?.estop) { setArmed(false); return; }
    if (!armed) return;
    const t = setTimeout(() => setArmed(false), 4000);
    return () => clearTimeout(t);
  }, [armed, s?.estop?.at]);
  const [selected, setSelected] = useState<number | null>(null);
  const list = shots.data ?? [];
  const firing = list.some((x) => x.state === 'SENT');
  const launcher = s?.launcher ?? null;
  const fireBlock = s?.estop ? '비상 정지 중에는 발사할 수 없습니다'
    : !s?.connected ? '로봇 연결 끊김'
    : !iHold ? '제어권을 먼저 획득하세요'
    : !launcher ? '투척 기구 응답 없음 (로봇 런치 · 연결 설정 launcher 확인)'
    : !launcher.ready ? `투척 기구 준비 안 됨${launcher.fault ? ` · ${launcher.fault}` : ''}`
    : firing ? '쏘는 중' : null;

  const fire = () => {
    if (!armed) { setArmed(true); return; }
    setArmed(false);
    act.run(async () => {
      const r = await api.launchFire(robotId!);
      setSelected(r.shotId);
      await shots.reload();
    });
  };

  const current = list.find((x) => x.shot_id === selected) ?? list[0] ?? null;
  // 목표점은 과녁을 옮기지 않는 한 같으므로, 아직 안 찍은 발사에는 바로 앞 기록의 목표점을 미리 넣는다
  const prevTarget = useMemo(() => {
    const p = list.find((x) => current && x.shot_id < current.shot_id && x.target_x != null);
    return p ? { x: p.target_x!, y: p.target_y! } : null;
  }, [list, current]);

  return (
    <Page title="투척 보정" width="wide">
      <div className="row wrap monitor-bar">
        <Picker label="로봇" icon="cpu" value={robotId} onChange={(v) => { setRobotId(v); setSelected(null); }}
          options={(robots.data ?? []).filter((r) => r.enabled).map((r) => ({
            value: r.robotId, label: `${r.code} · ${r.name}`, sub: r.connected ? (r.mission ? '작업 중' : '연결됨') : '연결 안 됨',
          }))} />
      </div>
      <ErrorBox msg={act.error || st.error || shots.error} />
      <EstopNotice robot={s} reload={st.reload} />
      {robotId && (
        <div className="monitor">
          <div className="main-view">
            <CameraView robotId={robotId} s={s} iHold={iHold} canAcquire={canAcquire} onAcquire={acquire} />
          </div>
          <div className="side">
            <div className="card">
              <div className={launcher?.ready ? 'ok' : 'bad'}>
                <Icon name={launcher?.ready ? 'checkmark.circle.fill' : 'xmark.circle.fill'} size={16} />{' '}
                투척 기구 {launcher ? (launcher.ready ? '준비됨' : '준비 안 됨') : '응답 없음'}
              </div>
              {launcher?.fault && <div className="muted small">{launcher.fault}</div>}
              <div className="launch-front">앞 거리 <b>{s?.frontObstacleM != null ? `${s.frontObstacleM.toFixed(2)} m` : '-'}</b></div>
              <div className="muted small">
                위치 {s?.mapPose ? `(${s.mapPose.x.toFixed(2)}, ${s.mapPose.y.toFixed(2)}) · ${(s.mapPose.yaw * 180 / Math.PI).toFixed(0)}°` : '-'}
              </div>
            </div>
            <div className="card">
              <div>제어권: {s?.control ? `${s.control.login} (${s.control.kind === 'MISSION' ? '점검 작업 중' : '조종'})` : '없음'}</div>
              {iHold ? (
                <button onClick={() => act.run(async () => { await api.releaseControl(robotId); await st.reload(); })}><Icon name="hand.raised.fill" size={16} />제어권 반납</button>
              ) : (
                <button className="primary" disabled={act.busy || !canAcquire} onClick={acquire}><Icon name="hand.raised.fill" size={16} />제어권 획득</button>
              )}
              <div className="muted small">방향키로 자리를 잡은 뒤 쏩니다. 앞 거리는 라이다 정면 최소 거리(과녁까지 거리)입니다.</div>
            </div>
            <button className={`danger launch-fire ${armed ? 'armed' : ''}`} disabled={!!fireBlock || act.busy} onClick={fire}>
              <Icon name="target" size={22} />{armed ? '한 번 더 누르면 발사' : firing ? '쏘는 중…' : '발사'}
            </button>
            {fireBlock && !firing && <div className="muted small">{fireBlock}</div>}
            <button className="danger estop" onClick={() => act.run(async () => { try { await api.estop(robotId); } finally { await st.reload(); } })}>
              <Icon name="exclamationmark.octagon.fill" size={22} />비상 정지
            </button>
          </div>
        </div>
      )}

      {current && <ShotEditor key={current.shot_id} shot={current} prevTarget={prevTarget} onSaved={shots.reload} />}

      {robotId && <ShotTable shots={list} selected={current?.shot_id ?? null} onSelect={setSelected} csvUrl={api.launchShotsCsvUrl(robotId)} />}
      {list.length > 0 && <Summary shots={list} />}
    </Page>
  );
}

/** 쏜 뒤 사진 한 장에 목표 · 맞은 곳을 찍고 결과 버튼을 고른다 */
function ShotEditor({ shot, prevTarget, onSaved }: { shot: LaunchShot; prevTarget: Pt; onSaved: () => void }) {
  const api = useApi();
  const act = useAction();
  const [pick, setPick] = useState<PickMode>(shot.target_x == null && !prevTarget ? 'target' : 'hit');
  const [target, setTarget] = useState<Pt>(shot.target_x != null ? { x: shot.target_x, y: shot.target_y! } : prevTarget);
  const [hit, setHit] = useState<Pt>(shot.hit_x != null ? { x: shot.hit_x, y: shot.hit_y! } : null);
  const [result, setResult] = useState<LaunchResult | null>(shot.result);
  const [note, setNote] = useState(shot.note ?? '');
  const [saved, setSaved] = useState(false);

  const click = (e: React.MouseEvent<HTMLDivElement>) => {
    const r = e.currentTarget.getBoundingClientRect();
    const p = { x: Math.min(1, Math.max(0, (e.clientX - r.left) / r.width)), y: Math.min(1, Math.max(0, (e.clientY - r.top) / r.height)) };
    if (pick === 'target') { setTarget(p); setPick('hit'); } else { setHit(p); }
    setSaved(false);
  };
  const save = () => act.run(async () => {
    await api.markLaunchShot(shot.shot_id, {
      targetX: target?.x ?? null, targetY: target?.y ?? null, hitX: hit?.x ?? null, hitY: hit?.y ?? null,
      result, note: note.trim() || null,
    });
    setSaved(true);
    onSaved();
  });
  const off = offsetCm({ ...shot, target_x: target?.x ?? null, target_y: target?.y ?? null, hit_x: hit?.x ?? null, hit_y: hit?.y ?? null });

  return (
    <Group header={`#${shot.shot_id} · ${fmtTime(shot.created_at)} · ${shot.login}`}
      footer="사진은 쏘고 난 직후 같은 자리에서 찍은 것입니다. 본 것을 떠올려 맞은 곳을 찍고, 사진 밖이거나 못 봤으면 결과 버튼만 고르세요. 목표점은 바로 앞 기록의 것을 이어 씁니다.">
      <div className="shot-editor">
        <div className="shot-photo" onClick={shot.has_photo ? click : undefined}>
          {shot.has_photo
            ? <img src={api.launchShotPhotoUrl(shot.shot_id)} alt="쏜 뒤 사진" draggable={false} />
            : <div className="novideo">{shot.state === 'SENT' ? '쏘는 중… 끝나면 사진이 나옵니다' : '사진 없음'}</div>}
          {target && <span className="mark target" style={{ left: `${target.x * 100}%`, top: `${target.y * 100}%` }} title="목표" />}
          {hit && <span className="mark hit" style={{ left: `${hit.x * 100}%`, top: `${hit.y * 100}%` }} title="맞은 곳" />}
        </div>
        <div className="shot-side">
          <div className={shot.state === 'FAILED' ? 'bad' : shot.state === 'DONE' ? 'ok' : 'muted'}>
            {shot.state === 'DONE' ? '투척 완료' : shot.state === 'FAILED' ? `실패 · ${shot.fail_reason ?? ''}` : '쏘는 중'}
          </div>
          <div>앞 거리 <b>{shot.front_m != null ? `${shot.front_m.toFixed(2)} m` : '-'}</b></div>
          <Segmented value={pick} onChange={setPick} options={[['target', '목표 찍기'], ['hit', '맞은 곳 찍기']]} />
          <div className="muted small">
            {pick === 'target' ? '사진에서 노린 곳(과녁 가운데)을 누르세요' : '사진에서 구슬이 맞은 곳을 누르세요'}
          </div>
          {off && <div>오차 가로 <b>{cm(off.dx)} cm</b> · 세로 <b>{cm(off.dy)} cm</b> <span className="muted small">(오른쪽 · 위 +, 대략)</span></div>}
          <div className="result-buttons">
            {RESULTS.map(([k, label]) => (
              <button key={k} className={result === k ? 'primary' : ''} onClick={() => { setResult(result === k ? null : k); setSaved(false); }}>{label}</button>
            ))}
          </div>
          <input placeholder="메모 (구슬 · 각도 · 전원 등)" value={note} maxLength={500} onChange={(e) => { setNote(e.target.value); setSaved(false); }} />
          <div className="row">
            <button className="primary" disabled={act.busy} onClick={save}><Icon name="checkmark" size={16} />저장</button>
            <button disabled={act.busy} onClick={() => { setHit(null); setSaved(false); }}>맞은 곳 지우기</button>
            <button disabled={act.busy}
              onClick={() => { if (confirm(`#${shot.shot_id} 기록을 지울까요?`)) act.run(async () => { await api.deleteLaunchShot(shot.shot_id); onSaved(); }); }}>
              <Icon name="trash" size={16} />기록 삭제
            </button>
            {saved && <span className="ok small">저장됨</span>}
          </div>
          <ErrorBox msg={act.error} />
        </div>
      </div>
    </Group>
  );
}

function ShotTable({ shots, selected, onSelect, csvUrl }: {
  shots: LaunchShot[]; selected: number | null; onSelect: (id: number) => void; csvUrl: string;
}) {
  return (
    <Group header={`발사 기록 (${shots.length})`} footer={<a href={csvUrl}>CSV 내려받기</a>}>
      {shots.length === 0 ? <div className="muted">아직 쏜 기록이 없습니다.</div> : (
        <table className="clickable">
          <thead><tr><th>#</th><th>시각</th><th>앞 거리</th><th>결과</th><th>오차(cm, 가로 · 세로)</th><th>상태</th></tr></thead>
          <tbody>
            {shots.map((x) => {
              const off = offsetCm(x);
              return (
                <tr key={x.shot_id} className={x.shot_id === selected ? 'selected' : ''} onClick={() => onSelect(x.shot_id)}>
                  <td>{x.shot_id}</td>
                  <td>{fmtTime(x.created_at)}</td>
                  <td>{x.front_m != null ? `${x.front_m.toFixed(2)} m` : '-'}</td>
                  <td>{x.result ? RESULT_LABEL[x.result] : <span className="muted">미입력</span>}</td>
                  <td>{off ? `${cm(off.dx)} · ${cm(off.dy)}` : '-'}</td>
                  <td className={x.state === 'FAILED' ? 'bad' : ''}>{x.state === 'DONE' ? '완료' : x.state === 'FAILED' ? '실패' : '쏘는 중'}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
      )}
    </Group>
  );
}

/** 앞 거리 10cm 구간별: 몇 발 · 맞음 비율 · 평균 오차. 어느 거리에서 잘 맞는지 본다 */
function Summary({ shots }: { shots: LaunchShot[] }) {
  const rows = useMemo(() => {
    const bins = new Map<number, LaunchShot[]>();
    shots.filter((x) => x.state === 'DONE' && x.front_m != null && x.result).forEach((x) => {
      const k = Math.round(x.front_m! * 10) / 10;
      bins.set(k, [...(bins.get(k) ?? []), x]);
    });
    return [...bins.entries()].sort((a, b) => a[0] - b[0]).map(([k, xs]) => {
      const offs = xs.map(offsetCm).filter((o): o is { dx: number; dy: number } => !!o);
      const avg = (f: (o: { dx: number; dy: number }) => number) => offs.length ? offs.reduce((t, o) => t + f(o), 0) / offs.length : null;
      return {
        k, n: xs.length, hit: xs.filter((x) => x.result === 'HIT').length,
        short: xs.filter((x) => x.result === 'SHORT').length, long: xs.filter((x) => x.result === 'LONG').length,
        dx: avg((o) => o.dx), dy: avg((o) => o.dy), marked: offs.length,
      };
    });
  }, [shots]);
  if (!rows.length) return null;
  return (
    <Group header="거리별 요약" footer="결과를 고른 완료 기록만 셉니다. 앞 거리를 10cm 단위로 묶었습니다. 오차는 두 점을 찍은 기록의 평균입니다(오른쪽 · 위 +).">
      <table>
        <thead><tr><th>앞 거리</th><th>발</th><th>맞음</th><th>짧음 · 김</th><th>평균 오차(cm, 가로 · 세로)</th></tr></thead>
        <tbody>
          {rows.map((r) => (
            <tr key={r.k}>
              <td>{r.k.toFixed(1)} m</td>
              <td>{r.n}</td>
              <td>{r.hit} ({Math.round((r.hit / r.n) * 100)}%)</td>
              <td>{r.short} · {r.long}</td>
              <td>{r.dx != null && r.dy != null ? `${cm(r.dx)} · ${cm(r.dy)} (${r.marked}발)` : '-'}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </Group>
  );
}
