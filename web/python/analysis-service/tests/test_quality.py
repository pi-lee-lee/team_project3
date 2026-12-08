"""사진 품질(재촬영 후보) 판정과 지점별 기준 덮어쓰기 시험. app.py 의 의존성(psycopg 등)이 있는 곳에서 돈다.
컨테이너에는 src 만 /app 으로 들어가 있으므로 저장소 루트에서 이렇게 돌린다:
    sed "s#parent.parent / 'src'))#parent.parent / 'src')); sys.path.insert(0, '/app')#" \\
        web/python/analysis-service/tests/test_quality.py | docker compose exec -T analysis-service python -
"""
import io
import sys
from pathlib import Path

import numpy as np
from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / 'src'))
import app  # noqa: E402

BASE = {'minBrightness': 60, 'maxBrightness': 200, 'minSharpness': 80, 'roi': [0.2, 0.2, 0.8, 0.8]}


def jpeg(arr):
    b = io.BytesIO()
    Image.fromarray(arr.astype(np.uint8)).convert('RGB').save(b, 'JPEG', quality=95)
    return b.getvalue()


def plain_wall(noise=2.0, level=128, seed=1):
    """무늬가 거의 없는 벽: 선명도가 낮게 나온다(흐린 사진은 아니다)."""
    rng = np.random.default_rng(seed)
    return jpeg(np.clip(level + rng.normal(0, noise, (240, 320)), 0, 255))


def test_merge():
    c = app.with_point_quality(BASE, {'quality': {'minSharpness': 50}})
    assert c['minSharpness'] == 50 and c['minBrightness'] == 60 and c['roi'] == BASE['roi'] and c['point'] == {'minSharpness': 50}
    assert app.with_point_quality(BASE, {'quality': {}}) == BASE          # 지점 기준이 없으면 기본 그대로
    assert app.with_point_quality(BASE, None) == BASE                       # 규칙 응답을 못 받아도 기본 그대로
    assert app.with_point_quality(BASE, {'quality': {'minSharpness': None}})['minSharpness'] == 80
    c = app.with_point_quality(BASE, {'quality': {'roi': [0.1, 0.3, 0.9, 0.7]}})
    assert c['roi'] == [0.1, 0.3, 0.9, 0.7] and c['minSharpness'] == 80 and c['point'] == {'roi': [0.1, 0.3, 0.9, 0.7]}
    for bad in ([0.5, 0.2, 0.45, 0.8], [0, 0, 1], [0, 0, 1.5, 1], 'x'):
        assert app.with_point_quality(BASE, {'quality': {'roi': bad}})['roi'] == BASE['roi'], bad   # 틀린 모양은 기본값
    print('merge: ok')


def test_point_threshold():
    img = plain_wall()
    s = app.analyze(img, BASE)['sharpness']
    assert 20 < s < 80, s                                                   # 기본 기준(80)으로는 '흐림'
    assert app.analyze(img, BASE)['verdict'] == 'RETAKE'
    low = app.with_point_quality(BASE, {'quality': {'minSharpness': s - 10}})
    r = app.analyze(img, low)
    assert r['verdict'] == 'OK' and r['criteria']['minSharpness'] == s - 10, r   # 그 지점 기준이면 정상
    dark = app.with_point_quality(BASE, {'quality': {'minBrightness': 140}})
    assert '너무 어두움' in app.analyze(img, dark)['reasons']                  # 밝기 기준도 지점 값으로
    print(f'point threshold: 민무늬 벽 선명도 {s:.0f} → 기본 RETAKE, 지점 기준 {s - 10:.0f} 이면 OK')


def test_point_roi():
    """왼쪽 절반은 무늬(선명), 오른쪽 절반은 민무늬 벽: 관심 영역을 무늬 쪽으로 두면 OK, 벽 쪽이면 RETAKE."""
    rng = np.random.default_rng(3)
    a = np.full((240, 320), 128.0)
    a[:, :160] = rng.integers(40, 220, (240, 160))
    img = jpeg(a)
    left = app.analyze(img, app.with_point_quality(BASE, {'quality': {'roi': [0.05, 0.1, 0.45, 0.9]}}))
    right = app.analyze(img, app.with_point_quality(BASE, {'quality': {'roi': [0.55, 0.1, 0.95, 0.9]}}))
    assert left['verdict'] == 'OK' and right['verdict'] == 'RETAKE', (left['sharpness'], right['sharpness'])
    print(f"point roi: 무늬 쪽 선명도 {left['sharpness']:.0f} OK · 벽 쪽 {right['sharpness']:.0f} RETAKE")


if __name__ == '__main__':
    for t in (test_merge, test_point_threshold, test_point_roi):
        t()
    print('ALL OK')
