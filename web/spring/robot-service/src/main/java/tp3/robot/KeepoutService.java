package tp3.robot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tp3.robot.adapter.RobotAdapter;

import java.util.List;
import java.util.Map;

/**
 * 금지구역: 관리자가 지도에 그려 둔 직사각형(공사 중인 구역 등). 실제 장애물이 없어도 로봇이 그 안으로 가지 않는다.
 *
 * 구역은 DB 에 두고, 목록 전체를 로봇에 보낸다(토픽 /inspection/keepout). 로봇 쪽 목표 브리지가 그 목록을
 * 계획 맵(전역 비용 지도)과 제어 맵(지역 비용 지도)에 막힌 칸으로 넣는다 — 그래서 달리는 도중에 그려도
 * 1 ~ 2초 안에 경로 검사가 "막힘"을 보고 다시 계획한다.
 * 목록은 바뀔 때마다, 그리고 5초마다 다시 보낸다(로봇 · 시뮬레이션이 다시 떠도 따로 할 일이 없다).
 */
@Service
public class KeepoutService {

    private static final Logger log = LoggerFactory.getLogger(KeepoutService.class);
    /** 구역 한 변의 최소 길이(m): 실수로 누른 점 하나가 구역이 되지 않게 */
    private static final double MIN_SIDE = 0.2;
    /** 로봇이 서 있는 자리 둘레 이만큼은 구역으로 덮을 수 없다(m): 덮으면 그 자리에서 계획이 거부돼 갇힌다 */
    private static final double ROBOT_CLEAR = 0.35;

    private final JdbcClient jdbc;
    private final RobotRegistry registry;
    private final RobotRepository repo;
    private final ObjectMapper om = new ObjectMapper();

    // ------------------------------------------------------------- 다른 로봇을 금지구역으로
    // 같은 지도의 다른 로봇 중 config "keepoutForOthers": true 인 로봇(라이다 높이보다 낮은 JetBot Nano)은 지도 위치에
    // 정사각형 금지구역(반변 PEER_HALF)으로, 그 로봇이 카메라로 찍은 임시 장애물(지도 보기의 scan 점)은 작은 칸으로 넣어
    // 보낸다. 로봇 쪽 코드는 그대로다. 0.5초마다 보고 바뀌었을 때만 다시 보낸다.
    // 같은 로봇에 다른 서버도 금지구역을 보내고 있으면 서로 덮어쓰므로, 이 서버에만 연결했을 때 쓴다.
    static final double PEER_HALF = 0.125 + 0.08;
    static final double MARK_HALF = 0.04;
    static final int MAX_MARKS = 80;
    private final Map<Long, List<double[]>> peerSent = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Long, Long> peerSentAt = new java.util.concurrent.ConcurrentHashMap<>();
    // 다른 서버(팀 서버)가 같은 로봇에 5초마다 자기 목록을 보내 덮어쓰므로, 다른 로봇 구역이 있으면 1초마다 다시 보낸다
    static final long PEER_REPUSH_MS = 300;   // 팀 서버(192.168.0.197)가 5초마다 빈 목록으로 덮어쓴다: 빈 틈을 0.3초 안으로(2026-12-22)
    static final double PEER_MOVE = 0.05;   // 이만큼 넘게 움직였을 때만 다시 보낸다(위치 떨림으로 계속 보내지 않게)

    private boolean keepoutForOthers(RobotRepository.Robot r) {
        try {
            return om.readTree(r.config()).path("keepoutForOthers").asBoolean(false);
        } catch (java.io.IOException e) {
            return false;
        }
    }

    /** robotId 에게 보낼 다른 로봇 구역 [x1, y1, x2, y2] */
    List<double[]> peerZones(long robotId, String map) {
        List<double[]> out = new java.util.ArrayList<>();
        RobotAdapter self = registry.adapterOrNull(robotId);
        RobotAdapter.Pose me = null;
        try {
            me = self == null ? null : self.mapView().pose();
        } catch (RuntimeException ignored) {
            // 위치 없음
        }
        for (RobotRepository.Robot r : repo.robots()) {
            if (r.robotId() == robotId || !r.enabled() || !keepoutForOthers(r)) continue;
            var bound = registry.mappedAdapterOrNull(r.robotId());
            if (bound == null || bound.adapter() == null || !map.equals(bound.map())) continue;
            RobotAdapter.MapView v;
            try {
                v = bound.adapter().mapView();
            } catch (RuntimeException e) {
                continue;
            }
            if (v.pose() == null) continue;
            double x = v.pose().x(), y = v.pose().y();
            // 내 몸체와 겹치는 구역은 넣지 않는다(그 자리에서 계획이 거부돼 갇힌다)
            if (me == null || Math.hypot(x - me.x(), y - me.y()) > PEER_HALF + ROBOT_CLEAR) {
                out.add(new double[]{x - PEER_HALF, y - PEER_HALF, x + PEER_HALF, y + PEER_HALF});
            }
            int n = 0;
            for (double[] q : v.scan() == null ? List.<double[]>of() : v.scan()) {
                if (n++ >= MAX_MARKS) break;
                if (me != null && Math.hypot(q[0] - me.x(), q[1] - me.y()) <= ROBOT_CLEAR) continue;
                out.add(new double[]{q[0] - MARK_HALF, q[1] - MARK_HALF, q[0] + MARK_HALF, q[1] + MARK_HALF});
            }
        }
        return out;
    }

    private static boolean changed(List<double[]> last, List<double[]> now) {
        if (last == null || last.size() != now.size()) return true;
        for (int i = 0; i < now.size(); i++) {
            if (Math.hypot(now.get(i)[0] - last.get(i)[0], now.get(i)[1] - last.get(i)[1]) > PEER_MOVE) return true;
        }
        return false;
    }

    @Scheduled(fixedDelay = 150)
    void pushPeers() {
        for (RobotRepository.Robot r : repo.robots()) {
            if (!r.enabled()) continue;
            var bound = registry.mappedAdapterOrNull(r.robotId());
            if (bound == null || bound.adapter() == null || bound.map() == null || bound.map().isBlank()) continue;
            List<double[]> now = peerZones(r.robotId(), bound.map());
            long age = System.currentTimeMillis() - peerSentAt.getOrDefault(r.robotId(), 0L);
            if (changed(peerSent.get(r.robotId()), now) || (!now.isEmpty() && age >= PEER_REPUSH_MS)) {
                push(r.robotId());
            }
        }
    }

    public KeepoutService(JdbcClient jdbc, RobotRegistry registry, RobotRepository repo) {
        this.jdbc = jdbc;
        this.registry = registry;
        this.repo = repo;
    }

    public List<Map<String, Object>> list(long robotId) {
        return zonesOnMap(robotId, repo.robot(robotId).map(r -> {
            try { return om.readTree(r.config()).path("map").textValue(); }
            catch (java.io.IOException e) { throw new IllegalStateException(e); }
        }).orElse(null));
    }

    private List<Map<String, Object>> zonesOnMap(long robotId, String map) {
        if (map == null || map.isBlank()) return List.of();
        return jdbc.sql("""
                        SELECT zone_id AS "zoneId", name, x_min AS "xMin", y_min AS "yMin", x_max AS "xMax", y_max AS "yMax",
                               created_by AS "createdBy", created_at AS "createdAt"
                        FROM keepout_zone z WHERE robot_id = ? AND map = ? ORDER BY zone_id""")
                .params(robotId, map).query().listOfRows();
    }

    public List<Map<String, Object>> create(long robotId, String name, double x1, double y1, double x2, double y2, String by) {
        repo.robot(robotId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        double xMin = Math.min(x1, x2), xMax = Math.max(x1, x2), yMin = Math.min(y1, y2), yMax = Math.max(y1, y2);
        if (!(xMax - xMin >= MIN_SIDE && yMax - yMin >= MIN_SIDE)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "구역이 너무 작습니다. 한 변이 " + MIN_SIDE + "m 이상이 되게 끌어 주세요");
        }
        var bound = registry.mappedAdapter(robotId);
        if (bound.map() == null || bound.map().isBlank())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "로봇 지도가 지정되지 않았습니다");
        RobotAdapter a = bound.adapter();
        RobotAdapter.Pose p = a == null ? null : a.mapView().pose();
        if (p != null && p.x() > xMin - ROBOT_CLEAR && p.x() < xMax + ROBOT_CLEAR
                && p.y() > yMin - ROBOT_CLEAR && p.y() < yMax + ROBOT_CLEAR) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "로봇이 그 구역 안(또는 바로 옆)에 있습니다. 로봇이 나간 뒤에 설정하세요");
        }
        String n = name == null ? "" : name.strip();
        jdbc.sql("INSERT INTO keepout_zone (robot_id, map, name, x_min, y_min, x_max, y_max, created_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
                .params(robotId, bound.map(), n.length() > 60 ? n.substring(0, 60) : n, xMin, yMin, xMax, yMax, by).update();
        push(robotId);
        return list(robotId);
    }

    public List<Map<String, Object>> delete(long robotId, long zoneId) {
        int n = jdbc.sql("DELETE FROM keepout_zone WHERE zone_id = ? AND robot_id = ?").params(zoneId, robotId).update();
        if (n == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "없는 구역입니다");
        }
        push(robotId);
        return list(robotId);
    }

    /** 구역 목록을 로봇에 보낸다. 연결되지 않은 로봇은 건너뛴다(다음 주기에 다시 보낸다). */
    private void push(long robotId) {
        var bound = registry.mappedAdapterOrNull(robotId);
        RobotAdapter a = bound.adapter();
        if (a == null || bound.map() == null || bound.map().isBlank()) {
            return;
        }
        ObjectNode msg = om.createObjectNode();
        ArrayNode zones = msg.putArray("zones");
        for (Map<String, Object> z : zonesOnMap(robotId, bound.map())) {
            ObjectNode o = zones.addObject();
            o.put("id", ((Number) z.get("zoneId")).longValue());
            o.put("x1", ((Number) z.get("xMin")).doubleValue());
            o.put("y1", ((Number) z.get("yMin")).doubleValue());
            o.put("x2", ((Number) z.get("xMax")).doubleValue());
            o.put("y2", ((Number) z.get("yMax")).doubleValue());
        }
        List<double[]> peers = peerZones(robotId, bound.map());
        long pid = -1;
        for (double[] z : peers) {
            ObjectNode o = zones.addObject();
            o.put("id", pid--);                 // 음수 = 다른 로봇(저장하지 않는 구역)
            o.put("x1", Math.round(z[0] * 1000) / 1000.0);
            o.put("y1", Math.round(z[1] * 1000) / 1000.0);
            o.put("x2", Math.round(z[2] * 1000) / 1000.0);
            o.put("y2", Math.round(z[3] * 1000) / 1000.0);
        }
        peerSent.put(robotId, peers);
        peerSentAt.put(robotId, System.currentTimeMillis());
        try {
            a.keepout(msg.toString());
        } catch (Exception e) {
            log.debug("keepout push to robot {} failed: {}", robotId, e.toString());
        }
    }

    @Scheduled(fixedDelay = 5000)
    void resend() {
        for (RobotRepository.Robot r : repo.robots()) {
            if (r.enabled()) {
                push(r.robotId());
            }
        }
    }
}
