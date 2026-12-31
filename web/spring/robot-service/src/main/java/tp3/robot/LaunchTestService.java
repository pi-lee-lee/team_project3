package tp3.robot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tp3.common.CurrentUser;
import tp3.robot.adapter.RobotAdapter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 투척 보정(관리자 "투척 보정" 탭): 제어권을 가진 사람이 직접 쏘고, 쏜 자리 · 앞 거리 · 쏜 뒤 사진을 남긴다.
 * 사람이 사진에 목표점 · 맞은 점을 찍고 결과(짧음 · 김 등)를 고르면 그 기록으로 사거리와 좌우 보정을 정한다.
 * 쏘는 일은 사건과 같은 ActuatorService(명령 번호로 한 번만 · 재전송 · 시간 초과)를 거친다.
 */
@Service
public class LaunchTestService {

    private static final Logger log = LoggerFactory.getLogger(LaunchTestService.class);
    static final Set<String> RESULTS = Set.of("HIT", "SHORT", "LONG", "LEFT", "RIGHT", "UNSEEN");
    private static final long WAIT_MS = 25_000;          // ActuatorService 시간 초과(20초)보다 조금 길게
    private static final long PHOTO_DELAY_MS = 500;      // 다 쏜 뒤 팔이 멈추고 사진을 찍기까지

    private static final String COLS = """
            shot_id, robot_id, command_id, login, state, fail_reason, map, x, y, yaw_deg, front_m,
            photo IS NOT NULL AS has_photo, target_x, target_y, hit_x, hit_y, result, note, created_at""";

    private final JdbcClient jdbc;
    private final RobotRepository repo;
    private final RobotRegistry registry;
    private final EstopService estops;
    private final ControlService control;
    private final MissionService missions;
    private final ActuatorService actuator;
    private final ObjectMapper om = new ObjectMapper();
    private final ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "launch-test");
        t.setDaemon(true);
        return t;
    });

    public LaunchTestService(JdbcClient jdbc, RobotRepository repo, RobotRegistry registry, ControlService control,
                             MissionService missions, ActuatorService actuator, EstopService estops) {
        this.estops = estops;
        this.jdbc = jdbc;
        this.repo = repo;
        this.registry = registry;
        this.control = control;
        this.missions = missions;
        this.actuator = actuator;
    }

    /** 한 발 쏜다. 제어권을 가진 사람만, 점검 · 출동 작업이 없을 때만. */
    public Map<String, Object> fire(long robotId, CurrentUser u) {
        estops.check(robotId);
        var robot = repo.robot(robotId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!control.isHolder(robotId, u.id())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "제어권을 먼저 획득하세요");
        }
        if (missions.active(robotId) != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "작업 중인 로봇은 시험 발사를 할 수 없습니다");
        }
        control.touch(robotId, u.id());
        RobotAdapter a = registry.adapter(robotId);
        RobotAdapter.Pose p = a.mapView().pose();
        Double front = a.state().frontObstacleM();
        String commandId = "test-" + UUID.randomUUID();
        estops.check(robotId);
        long shotId = jdbc.sql("""
                        INSERT INTO launch_shot (robot_id, command_id, login, state, map, x, y, yaw_deg, front_m)
                        VALUES (?, ?, ?, 'SENT', ?, ?, ?, ?, ?) RETURNING shot_id""")
                .params(robotId, commandId, u.login(), mapName(robot.config()),
                        p == null ? null : p.x(), p == null ? null : p.y(), p == null ? null : Math.toDegrees(p.yaw()),
                        front)
                .query(Long.class).single();
        try {
            actuator.actuate(robotId, null, commandId, "LAUNCH", 1, "{}");
        } catch (RuntimeException e) {
            finish(shotId, "FAILED", e instanceof ResponseStatusException r ? r.getReason() : e.getMessage(), null);
            throw e;
        }
        long started = System.currentTimeMillis();
        sched.schedule(() -> follow(shotId, robotId, commandId, started), 300, TimeUnit.MILLISECONDS);
        return Map.of("shotId", shotId, "state", "SENT");
    }

    /** 명령이 끝날 때까지 지켜보다가, 끝나면 사진을 찍어 남긴다. */
    private void follow(long shotId, long robotId, String commandId, long started) {
        try {
            var cmd = repo.actuatorCommand(commandId).orElse(null);
            String state = cmd == null ? null : String.valueOf(cmd.get("state"));
            if ("DONE".equals(state) || "FAILED".equals(state)) {
                String reason = null;
                if ("FAILED".equals(state)) {
                    JsonNode r = om.readTree(String.valueOf(cmd.get("result")));
                    reason = (r.path("code").asText("") + " " + r.path("reason").asText("")).strip();
                }
                String why = reason;
                sched.schedule(() -> photo(shotId, robotId, state, why), PHOTO_DELAY_MS, TimeUnit.MILLISECONDS);
                return;
            }
            if (System.currentTimeMillis() - started > WAIT_MS) {
                photo(shotId, robotId, "FAILED", "투척 기구가 시간 안에 끝을 알리지 않았습니다");
                return;
            }
        } catch (Exception e) {
            log.debug("launch test follow {}: {}", shotId, e.toString());
        }
        sched.schedule(() -> follow(shotId, robotId, commandId, started), 300, TimeUnit.MILLISECONDS);
    }

    private void photo(long shotId, long robotId, String state, String reason) {
        byte[] img = null;
        try {
            img = registry.adapter(robotId).snapshot();
        } catch (Exception e) {
            log.info("투척 보정 {}: 사진을 받지 못함 {}", shotId, e.toString());
        }
        finish(shotId, state, reason, img);
    }

    private void finish(long shotId, String state, String reason, byte[] photo) {
        jdbc.sql("""
                        UPDATE launch_shot SET state = ?, fail_reason = CAST(? AS text), photo = coalesce(CAST(? AS bytea), photo),
                               updated_at = now()
                        WHERE shot_id = ?""")
                .params(state, reason == null || reason.isBlank() ? null : reason, photo, shotId).update();
    }

    public List<Map<String, Object>> list(long robotId, int limit) {
        return jdbc.sql("SELECT " + COLS + " FROM launch_shot WHERE robot_id = ? ORDER BY shot_id DESC LIMIT ?")
                .params(robotId, Math.max(1, Math.min(limit, 1000))).query().listOfRows();
    }

    public byte[] photo(long shotId) {
        List<byte[]> rows = jdbc.sql("SELECT photo FROM launch_shot WHERE shot_id = ? AND photo IS NOT NULL").param(shotId)
                .query((rs, i) -> rs.getBytes(1)).list();
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 사람이 찍은 목표점 · 맞은 점(사진 비율 0~1, 없으면 null)과 결과 · 메모를 저장한다. */
    public Map<String, Object> mark(long shotId, JsonNode body) {
        String result = body.path("result").isTextual() ? body.path("result").asText() : null;
        if (result != null && !RESULTS.contains(result)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "결과는 " + RESULTS + " 가운데 하나여야 합니다");
        }
        String note = body.path("note").isTextual() ? body.path("note").asText().strip() : null;
        if (note != null && note.length() > 500) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "메모는 500자까지입니다");
        }
        int n = jdbc.sql("""
                        UPDATE launch_shot SET target_x = ?, target_y = ?, hit_x = ?, hit_y = ?, result = ?, note = ?,
                               updated_at = now()
                        WHERE shot_id = ?""")
                .params(ratio(body, "targetX"), ratio(body, "targetY"), ratio(body, "hitX"), ratio(body, "hitY"),
                        result, note == null || note.isEmpty() ? null : note, shotId)
                .update();
        if (n == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return jdbc.sql("SELECT " + COLS + " FROM launch_shot WHERE shot_id = ?").param(shotId).query().singleRow();
    }

    public void delete(long shotId) {
        jdbc.sql("DELETE FROM launch_shot WHERE shot_id = ?").param(shotId).update();
    }

    private static Float ratio(JsonNode body, String key) {
        JsonNode v = body.path(key);
        if (v.isMissingNode() || v.isNull()) {
            return null;
        }
        if (!v.isNumber() || v.asDouble() < 0 || v.asDouble() > 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, key + " 는 0~1 사이의 비율이어야 합니다");
        }
        return (float) v.asDouble();
    }

    private String mapName(String config) {
        try {
            return om.readTree(config).path("map").textValue();
        } catch (Exception e) {
            return null;
        }
    }

    /** CSV(엑셀에서 열 수 있게 BOM 포함). 사진은 넣지 않는다. */
    public String csv(long robotId) {
        StringBuilder sb = new StringBuilder("﻿shot_id,created_at,login,state,map,x,y,yaw_deg,front_m,"
                + "target_x,target_y,hit_x,hit_y,result,note,fail_reason\n");
        for (Map<String, Object> r : list(robotId, 1000)) {
            Map<String, Object> m = new LinkedHashMap<>(r);
            String[] keys = {"shot_id", "created_at", "login", "state", "map", "x", "y", "yaw_deg", "front_m",
                    "target_x", "target_y", "hit_x", "hit_y", "result", "note", "fail_reason"};
            for (int i = 0; i < keys.length; i++) {
                Object v = m.get(keys[i]);
                String s = v == null ? "" : v.toString();
                if (s.contains(",") || s.contains("\"") || s.contains("\n")) {
                    s = "\"" + s.replace("\"", "\"\"") + "\"";
                }
                sb.append(i == 0 ? "" : ",").append(s);
            }
            sb.append('\n');
        }
        return sb.toString();
    }
}
