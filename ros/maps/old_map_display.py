"""old_map(실물 Waffle Pi 지도)의 웹 표시용 그림을 직선 벽으로 다시 그린다.

SLAM 지도는 벽이 들쭉날쭉하고 칸막이가 끊겨 보여서, 원본 격자(old_map.pgm)에서 잰 벽 위치를
칸 단위(PGM 기준: 왼쪽 위가 0, 아래로 증가)로 적어 두고 직선으로 그린다. 바깥벽에서 3칸 여유만
남기고 잘라서, robot-service 가 자른 범위에 맞춘 원점·크기를 화면에 알려 준다
(DrawnMaps.java 의 값과 같아야 한다). 주행에 쓰는 지도에는 영향이 없다.

    python3 ros/maps/old_map_display.py   # → web/spring/robot-service/src/main/resources/maps/old_map.png
"""
from pathlib import Path
from PIL import Image, ImageDraw
SRC_W, SRC_H, RES, OX, OY = 148, 131, 0.05, -1.311, -3.978
C0, R0, C1, R1 = 8, 9, 116, 99          # 자를 범위(칸 경계): 바깥벽에서 약 3칸 여유
OUT, SS = 8, 4                            # 칸당 8px, 4배로 그려 줄여서 계단 없앰
K = OUT * SS
FLOOR, BLOCKED, WALL = (255, 255, 255), (209, 209, 214), (44, 44, 46)
WALL_W = 0.8                              # 벽 굵기(칸) = 4cm·표시용
# 2026-12-14 새로 딴 지도: 안쪽 칸막이 없음. 왼쪽 아래와 아래 왼쪽이 조금 더 튀어나와 있다
outline = [(18, 12), (112, 12), (112, 81), (66, 81), (66, 95.5), (11.5, 95.5), (11.5, 59), (18, 59)]
box = (34, 23, 45.5, 39.5)
box_line = [(box[0], box[1]), (box[2], box[1]), (box[2], box[3]), (box[0], box[3])]
walls = [w for line in (outline, box_line) for w in zip(line, line[1:] + line[:1])]
P = lambda c, r: ((c - C0) * K, (r - R0) * K)
w, h = C1 - C0, R1 - R0
im = Image.new('RGB', (w * K, h * K), BLOCKED)
d = ImageDraw.Draw(im)
d.polygon([P(*p) for p in outline], fill=FLOOR)
d.rectangle([P(box[0], box[1]), P(box[2], box[3])], fill=BLOCKED)
hw = WALL_W / 2
for (a, b), (c, e) in walls:
    d.rectangle([P(min(a, c) - hw, min(b, e) - hw), P(max(a, c) + hw, max(b, e) + hw)], fill=WALL)
im = im.resize((w * OUT, h * OUT), Image.LANCZOS)
out = Path(__file__).resolve().parents[2] / 'web/spring/robot-service/src/main/resources/maps/old_map.png'
im.save(out)
# 자른 격자의 원점: 아래쪽 가장자리 = PGM 행 R1 → ROS 행 SRC_H - R1
print(f'width={w} height={h} originX={OX + C0 * RES:.3f} originY={OY + (SRC_H - R1) * RES:.3f}')
