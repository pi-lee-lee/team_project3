"""OBJECT: 물체 유무·위치.

detector 'model'(규칙 화면이 새 규칙에 채우는 값 — formDefault: 모델 fire_v1 · 클래스 fire_extinguisher): 학습한 인식 모델(yolo.py, ONNX)로 찾는다. className(쉼표로 여러 개, 비우면 모든 클래스)에서 excludeClasses 를 뺀
  클래스 가운데 신뢰도 · 크기 기준을 넘는 상자 하나를 쓴다. 기대 영역이 있으면 영역 안의 것을 먼저 고른다
  (expect ABSENT: 영역 안에 하나라도 있으면 PRESENT). 모델 파일이 없거나 onnxruntime 이 없으면 그 규칙만 '판독기 오류(UNKNOWN)'.
  모델: fire_v1(직접 학습한 소화기) · coco_v8n(일반 물체 80종 — 비상구 앞 통로 물건처럼 '무엇이든 있으면 안 됨'에 쓴다)
detector 'color'(모델이 없던 때의 방식): 지정한 색의 가장 큰 덩어리를 물체로 본다. 사진 전체에서 찾고 영역은 판정에만 쓴다.
  빨간 것이면 무엇이든 잡는다(소화기를 치운 받침대도 '있음') — 소화기에는 쓰지 않는다.
  판독할 때 빈 항목은 default 로 채우므로(with_defaults) default 는 예전 값(color · 빈 모델 · 빈 클래스)을 그대로 둔다 —
  바꾸면 클래스를 적지 않은 비상구 앞 coco_v8n 규칙까지 소화기만 찾게 된다. 화면에 채우는 값은 formDefault 로 따로 준다.
못 찾음 자체가 값이다: expect PRESENT → IN_REGION / OUT_OF_REGION / MISSING, expect ABSENT → ABSENT / PRESENT.
"""
from __future__ import annotations

from .base import RED, Frame, Located, Reading, blobs, color_mask, hsv_schema, ratio_box, to_hsv
from .yolo import model_names


class ObjectChecker:
    kind = 'OBJECT'
    version = 'object-3'
    value_type = 'label'
    labels = ['IN_REGION', 'OUT_OF_REGION', 'MISSING', 'ABSENT', 'PRESENT']
    _schema = {
        'type': 'object',
        'properties': {
            'label': {'type': 'string', 'title': '물체 이름표(기록용)', 'default': ''},
            'expect': {'type': 'string', 'title': '기대 상태(PRESENT: 있어야 함, ABSENT: 없어야 함)',
                       'enum': ['PRESENT', 'ABSENT'], 'default': 'PRESENT'},
            'detector': {'type': 'string', 'title': '찾는 방식(color: 색 덩어리, model: 학습한 인식 모델)',
                         'enum': ['color', 'model'], 'default': 'color', 'formDefault': 'model'},
            'color': hsv_schema('물체 색 범위(color 방식)', RED),
            'minAreaRatio': {'type': 'number', 'title': '물체로 인정하는 최소 면적(사진 넓이 대비 비율)', 'default': 0.003,
                             'minimum': 0, 'maximum': 1},
            'minConfidence': {'type': 'number', 'title': '찾았다고 보는 최소 신뢰도(0~1)', 'default': 0.4,
                              'minimum': 0, 'maximum': 1},
            'model': {'type': 'string', 'title': '인식 모델(model 방식: fire_v1 소화기 · coco_v8n 일반 물체)', 'default': '', 'formDefault': 'fire_v1'},
            'className': {'type': 'string', 'title': '찾을 클래스 이름(model 방식, 예: fire_extinguisher. 쉼표로 여러 개, 비우면 모든 클래스)',
                          'default': '', 'formDefault': 'fire_extinguisher'},
            'excludeClasses': {'type': 'string', 'title': '빼는 클래스 이름(model 방식, 쉼표로 여러 개, 예: person)', 'default': ''},
        },
    }

    @property
    def params_schema(self) -> dict:
        """모델 칸은 고르는 목록이다: 모델 폴더의 .onnx 파일을 그때그때 읽어 채운다(새 모델 파일을 넣으면 바로 목록에 뜬다)."""
        props = dict(self._schema['properties'])
        props['model'] = {**props['model'], 'enum': model_names()}
        return {**self._schema, 'properties': props}

    def locate(self, frame: Frame, params: dict, region=None):
        data = {'region': list(region) if region is not None else None, 'areaRatio': 0.0}
        if params.get('detector', 'color') == 'model':
            return self._locate_model(frame, params, data)
        if params.get('detector', 'color') != 'color':
            raise ValueError(f'알 수 없는 찾는 방식: {params.get("detector")}')
        h, s, v = hsv = to_hsv(frame.rgb)
        found = blobs(color_mask(hsv, params.get('color'), RED))
        if not found:
            return Located(None, 0.0, data)
        b = found[0]
        area = b.count / float(frame.width * frame.height)
        min_area = max(float(params.get('minAreaRatio', 0.003)), 1e-9)
        confidence = 0.5 * min(1.0, area / (4 * min_area)) + 0.5 * float(s[b.mask].mean())
        data['areaRatio'] = round(area, 5)
        if area < min_area or confidence < float(params.get('minConfidence', 0.4)):
            return Located(None, confidence, data)     # 너무 작거나 흐릿함: 못 찾은 것으로 본다
        return Located(ratio_box(frame, *b.bbox), confidence, data)

    def _locate_model(self, frame: Frame, params: dict, data: dict) -> Located:
        from .yolo import get_model
        model = get_model(params.get('model') or '')
        names = lambda key: {n.strip() for n in str(params.get(key) or '').split(',') if n.strip()}   # noqa: E731
        want, skip = names('className'), names('excludeClasses')
        min_conf = float(params.get('minConfidence', 0.4))
        min_area = float(params.get('minAreaRatio', 0.003))
        dets = [d for d in model.detect(frame.rgb, conf=min(0.1, min_conf)) if (not want or d[0] in want) and d[0] not in skip]
        data['detections'] = [{'class': c, 'confidence': round(p, 3), 'bbox': ratio_box(frame, *b)} for c, p, b in dets[:5]]
        area_of = lambda b: (b[2] - b[0]) * (b[3] - b[1]) / float(frame.width * frame.height)   # noqa: E731
        ok = [d for d in dets if d[1] >= min_conf and area_of(d[2]) >= min_area]   # 신뢰도 · 크기 기준을 넘는 것
        region = data.get('region')
        if region is not None:                         # 기대 영역 안(상자 가운데 기준)의 것을 먼저
            inside = [d for d in ok if region[0] <= (d[2][0] + d[2][2]) / 2 / frame.width <= region[2]
                      and region[1] <= (d[2][1] + d[2][3]) / 2 / frame.height <= region[3]]
            ok = inside or ok
        if not ok:
            best = dets[0][1] if dets else 0.0
            return Located(None, best, data)            # 없거나 신뢰도가 낮거나 너무 작음: 못 찾은 것으로 본다
        cls, conf, (x0, y0, x1, y1) = ok[0]
        data.update(areaRatio=round(area_of((x0, y0, x1, y1)), 5), modelClass=cls)
        return Located(ratio_box(frame, x0, y0, x1, y1), conf, data)

    def read(self, frame: Frame, located: Located, params: dict) -> Reading:
        evidence = {'label': params.get('label') or None, 'areaRatio': located.data.get('areaRatio', 0.0)}
        if 'detections' in located.data:
            evidence['detections'] = located.data['detections']
        region, box = located.data.get('region'), located.bbox
        inside = False
        if box is not None:
            cx, cy = (box[0] + box[2]) / 2, (box[1] + box[3]) / 2
            inside = region is None or (region[0] <= cx <= region[2] and region[1] <= cy <= region[3])
        conf = round(located.confidence, 2)
        if params.get('expect', 'PRESENT') == 'ABSENT':
            if inside:
                what = f" ({located.data['modelClass']} {conf:.2f})" if located.data.get('modelClass') else ''
                return Reading('PRESENT', None, conf, evidence, f'없어야 할 물체가 기대 영역 안에 있음{what}')
            return Reading('ABSENT', None, round(1.0 - located.confidence, 2) if box is None else conf, evidence,
                           '기대 영역에 물체 없음')
        if box is None:
            return Reading('MISSING', None, round(1.0 - located.confidence, 2), evidence, '물체를 찾지 못함')
        if inside:
            return Reading('IN_REGION', None, conf, evidence, '기대 영역 안에서 발견')
        return Reading('OUT_OF_REGION', None, conf, evidence, '기대 영역 밖에서 발견')
