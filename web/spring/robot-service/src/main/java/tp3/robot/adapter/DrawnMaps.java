package tp3.robot.adapter;

import java.io.InputStream;
import java.util.List;

/**
 * 손으로 다듬은 표시용 지도. 받은 점유 격자가 등록된 지도와 크기·해상도·원점이 같으면
 * MapRenderer 대신 미리 그린 그림(resources/maps)과 잘라 낸 범위의 원점·크기를 쓴다.
 * 그림과 값은 ros/maps/*_display.py 가 만든다(값이 서로 같아야 로봇 위치가 맞는다).
 * 주행 판단(Grid)에는 쓰지 않고 화면 표시에만 쓴다.
 */
final class DrawnMaps {
    /** src*: 받은 격자와 맞춰 볼 값, width·height·originX·originY: 그림이 덮는 범위(칸, m). */
    private record Entry(String png, int srcW, int srcH, double srcRes, double srcX, double srcY,
                         int width, int height, double originX, double originY) {
    }

    /** 실물 Waffle Pi 지도 old_map(148×131, 0.05m). 바깥벽에서 3칸 여유로 자름. */
    private static final List<Entry> ENTRIES = List.of(
            new Entry("/maps/old_map.png", 148, 131, 0.05, -1.311, -3.978, 108, 90, -0.911, -2.378));

    record Drawn(byte[] png, int width, int height, double originX, double originY) {
    }

    private DrawnMaps() {
    }

    static Drawn find(int w, int h, double res, double ox, double oy) {
        for (Entry e : ENTRIES) {
            if (e.srcW == w && e.srcH == h && near(e.srcRes, res, 1e-6) && near(e.srcX, ox, 1e-3)
                    && near(e.srcY, oy, 1e-3)) {
                try (InputStream in = DrawnMaps.class.getResourceAsStream(e.png)) {
                    if (in != null) {
                        return new Drawn(in.readAllBytes(), e.width, e.height, e.originX, e.originY);
                    }
                } catch (Exception ignored) {
                    // 그림을 못 읽으면 MapRenderer 로 그린다
                }
            }
        }
        return null;
    }

    private static boolean near(double a, double b, double eps) {
        return Math.abs(a - b) < eps;
    }
}
