package tp3.robot;

import tp3.robot.adapter.RobotAdapter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 투척 위치 후보 계산: 대상에서 사거리만큼 떨어져 대상을 바라보는 자세들 가운데
 * (1) 로봇이 설 수 있고(주변이 빈 칸) (2) 대상과의 사이에 벽이 없는 것을 고른다.
 * 순서: 대상을 정면에서 보는 자세 먼저(설 수 있는 방향들의 한가운데 = 대상이 붙은 벽의 정면), 그다음 로봇에 가까운 순.
 * 갈 수 있는지(경로)는 여기서 보지 않는다 — 실제로 보내 보고 막히면 다음 후보로 넘어간다.
 */
final class Standoff {

    private static final double ROBOT_RADIUS = 0.24;   // 터틀봇3 와플 파이의 바깥 반지름 + 여유
    private static final double NEAR_TARGET = 0.15;    // 대상이 벽면에 붙어 있으므로 대상 바로 앞(벽 칸)은 막혀 있어도 된다.
                                                       // 너무 크게 잡으면 벽 반대편 방에서도 '보인다'고 판단한다

    private static final double RAY_BACK = 0.1;
    private static final double WALL_R = 0.4;       // 벽의 정면 방향을 구할 때 대상 둘레에서 벽 칸을 모으는 반지름      // raycast: 벽 칸에서 로봇 쪽으로 당기는 거리

    private Standoff() {
    }

    static List<Map<String, Object>> candidates(RobotAdapter.Grid g, RobotAdapter.Pose robot, double tx, double ty,
                                                double range, double tolerance, int max) {
        List<Map<String, Object>> out = new ArrayList<>();
        double[] ranges = tolerance > 0 ? new double[]{range, range - tolerance, range + tolerance} : new double[]{range};
        for (double r : ranges) {
            for (int deg = 0; deg < 360; deg += 10) {
                double a = Math.toRadians(deg);
                double x = tx + r * Math.cos(a);
                double y = ty + r * Math.sin(a);
                if (!clear(g, x, y) || !lineOfSight(g, x, y, tx, ty)) {
                    continue;
                }
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("x", round(x));
                c.put("y", round(y));
                c.put("yaw", round(Math.atan2(ty - y, tx - x)));
                c.put("rangeM", round(r));
                c.put("distanceFromRobot", robot == null ? 0.0 : round(Math.hypot(x - robot.x(), y - robot.y())));
                out.add(c);
            }
        }
        // 대상이 붙은 벽의 정면 방향: 지도에서 대상 둘레의 벽 칸으로 벽의 방향을 구해 그 수직 방향을 쓴다.
        // 벽 칸이 모자라면 예전처럼 설 수 있는 방향들의 평균을 쓴다(앞이 한쪽만 막혀 있으면 평균이 쏠려 비스듬한 자리를 정면으로 착각한다)
        Double normal = wallNormal(g, tx, ty);
        double front;
        if (normal != null) {
            front = normal;
        } else {
            double sx = 0;
            double sy = 0;
            for (var c : out) {
                sx += (double) c.get("x") - tx;
                sy += (double) c.get("y") - ty;
            }
            front = Math.atan2(sy, sx);
        }
        for (var c : out) {
            double a = Math.atan2((double) c.get("y") - ty, (double) c.get("x") - tx);
            double off = Math.abs(Math.atan2(Math.sin(a - front), Math.cos(a - front)));
            c.put("offAxisDeg", (double) Math.round(Math.toDegrees(off)));
        }
        // 사거리가 정확한 것 먼저 → 정면에 가까운 것(10° 단위) → 로봇에 가까운 순
        out.sort(Comparator.<Map<String, Object>>comparingDouble(c -> Math.abs((double) c.get("rangeM") - range))
                .thenComparingDouble(c -> Math.floor((double) c.get("offAxisDeg") / 10))
                .thenComparingDouble(c -> (double) c.get("distanceFromRobot")));
        return out.size() > max ? out.subList(0, max) : out;
    }

    /**
     * 대상(벽에서 조금 앞에 잡은 열원 자리) 둘레 WALL_R 안의 막힌 칸들로 벽의 방향을 구하고(주성분),
     * 그 수직 방향 가운데 대상 쪽(빈 쪽)을 가리키는 각도를 돌려준다. 벽이 곧지 않으면(모서리 등) 벽 칸 평균에서 대상 쪽 방향,
     * 벽 칸이 모자라면 null.
     */
    static Double wallNormal(RobotAdapter.Grid g, double tx, double ty) {
        double r = g.resolution();
        java.util.List<double[]> pts = new ArrayList<>();
        for (double dx = -WALL_R; dx <= WALL_R; dx += r) {
            for (double dy = -WALL_R; dy <= WALL_R; dy += r) {
                if (dx * dx + dy * dy <= WALL_R * WALL_R && cell(g, tx + dx, ty + dy) > 50) {
                    pts.add(new double[]{tx + dx, ty + dy});
                }
            }
        }
        if (pts.size() < 4) {
            return null;
        }
        double mx = 0;
        double my = 0;
        for (var p : pts) {
            mx += p[0];
            my += p[1];
        }
        mx /= pts.size();
        my /= pts.size();
        double sxx = 0;
        double syy = 0;
        double sxy = 0;
        for (var p : pts) {
            sxx += (p[0] - mx) * (p[0] - mx);
            syy += (p[1] - my) * (p[1] - my);
            sxy += (p[0] - mx) * (p[1] - my);
        }
        double toTx = tx - mx;
        double toTy = ty - my;
        // 2x2 공분산의 고유값: 큰 쪽 = 벽을 따라, 작은 쪽 = 벽에 수직
        double tr = sxx + syy;
        double det = sxx * syy - sxy * sxy;
        double disc = Math.sqrt(Math.max(0, tr * tr / 4 - det));
        double big = tr / 2 + disc;
        double small = tr / 2 - disc;
        if (big <= 0 || small / big > 0.3) {
            return Math.hypot(toTx, toTy) < 1e-6 ? null : Math.atan2(toTy, toTx);   // 곧은 벽이 아니다
        }
        double along = 0.5 * Math.atan2(2 * sxy, sxx - syy);
        double nx = -Math.sin(along);
        double ny = Math.cos(along);
        if (nx * toTx + ny * toTy < 0) {
            nx = -nx;
            ny = -ny;
        }
        return Math.atan2(ny, nx);
    }

    private static int cell(RobotAdapter.Grid g, double x, double y) {
        int cx = (int) Math.floor((x - g.originX()) / g.resolution());
        int cy = (int) Math.floor((y - g.originY()) / g.resolution());
        if (cx < 0 || cy < 0 || cx >= g.width() || cy >= g.height()) {
            return -1;
        }
        return g.cells()[cy * g.width() + cx];
    }

    /** 로봇 반지름 안이 모두 빈 칸(0)인가. 모르는 칸(-1)도 설 수 없는 곳으로 본다. */
    private static boolean clear(RobotAdapter.Grid g, double x, double y) {
        double step = g.resolution();
        for (double dx = -ROBOT_RADIUS; dx <= ROBOT_RADIUS; dx += step) {
            for (double dy = -ROBOT_RADIUS; dy <= ROBOT_RADIUS; dy += step) {
                if (dx * dx + dy * dy <= ROBOT_RADIUS * ROBOT_RADIUS && cell(g, x + dx, y + dy) != 0) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean lineOfSight(RobotAdapter.Grid g, double x, double y, double tx, double ty) {
        double d = Math.hypot(tx - x, ty - y);
        int n = (int) Math.ceil(d / (g.resolution() / 2));
        for (int i = 0; i <= n; i++) {
            double t = (double) i / n;
            if (d * (1 - t) < NEAR_TARGET) {
                break;
            }
            if (cell(g, x + (tx - x) * t, y + (ty - y) * t) > 50) {
                return false;
            }
        }
        return true;
    }

    /**
     * (x, y) 에서 방향 angle(rad)로 나아가 처음 만나는 막힌 칸(벽 · 설비)의 자리. maxM 안에 없으면 null.
     * 순찰 감시가 사진 속 열원 방향을 지도 위 자리로 바꿀 때 쓴다(열원은 벽에 붙은 판이다). 출발점 둘레(로봇 몸통)는 건너뛴다.
     * 돌려주는 자리는 벽 칸에서 로봇 쪽으로 RAY_BACK 만큼 당긴 곳이다 — 벽 칸 위를 대상으로 잡으면 벽 반대편 방에서도
     * '보인다'고 판단해(lineOfSight 는 대상 둘레 NEAR_TARGET 을 건너뛴다) 판 뒷면 쪽으로 로봇을 보내게 된다.
     */
    static Map<String, Object> ray(RobotAdapter.Grid g, double x, double y, double angle, double maxM) {
        double step = g.resolution() / 2;
        for (double d = ROBOT_RADIUS; d <= maxM; d += step) {
            double px = x + d * Math.cos(angle);
            double py = y + d * Math.sin(angle);
            int c = cell(g, px, py);
            if (c > 50) {
                double back = Math.max(ROBOT_RADIUS, d - RAY_BACK);
                Map<String, Object> hit = new LinkedHashMap<>();
                hit.put("x", round(x + back * Math.cos(angle)));
                hit.put("y", round(y + back * Math.sin(angle)));
                hit.put("distanceM", round(d));
                return hit;
            }
        }
        return null;
    }

    private static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }
}
