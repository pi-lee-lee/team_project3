package tp3.inspection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import tp3.common.CurrentUser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 사건(화재 대응)의 흐름을 끌고 간다. 상태 흐름은 docs/design/INTERFACES.md 7장 F1.
 *
 *   DETECTED → DISPATCHED → ARRIVED → (재판독) → AWAITING_APPROVAL → LAUNCHING → (투척 후 판독) → RESOLVED
 *                                                                                └ 열원이 남음 → MONITORING(현장 감시) ┘
 *                                               └ 자동 모드 · 비상 확인 ┘                 (또는 DISMISSED / FAILED)
 *
 * 열원(경고, 종류 HEAT)도 같은 흐름을 탄다: DETECTED → DISPATCHED(열원 앞 heat.check_distance_m) → ARRIVED → 몇 번 찍어 확인
 *   → 과열이면 사진과 함께 열원 경고(HEAT_WARNING)를 열고 해결로 닫는다 / 정상이면 기록만 남기고 닫는다 / 화재면 화재(FIRE)로 올려
 *   재판독 · 투척 흐름을 이어 간다. 투척은 화재만 한다.
 * 점검(순찰) 중에 출동하면 그 작업을 멈추고, 사건이 끝나면 남은 지점으로 순찰을 이어 간다(resumePatrols, 설정 patrol.resume).
 * 판단은 모두 여기(서버)서 한다: 누구를 보낼지, 재판독 결과가 무엇인지, 쏠지 말지.
 * 로봇은 이동(출동 미션)과 투척 명령을 실행하고 결과를 사건 기록으로 알린다.
 * 2초마다 열린 사건을 보고 상태에 맞는 다음 일을 한다 — 서비스가 재시작되어도 DB 의 상태에서 이어진다.
 */
@Service
public class IncidentService {

    private static final Logger log = LoggerFactory.getLogger(IncidentService.class);
    /** 사람이 닫을 때까지 열려 있는 상태(FAILED 도 사람이 확인해 닫는다). */
    private static final Set<String> CLOSED = Set.of("RESOLVED", "DISMISSED");
    private static final CurrentUser SYSTEM = new CurrentUser(0, "system", "SYSTEM");
    private static final Duration DISPATCH_TIMEOUT = Duration.ofSeconds(120);

    private final JdbcClient jdbc;
    private final Store store;
    private final TaskService tasks;
    private final AlertService alerts;
    private final RuleService rules;
    private final SettingsService settings;
    private final RestClient robot;
    private final Path photoDir;
    private final ObjectMapper om = new ObjectMapper();

    public IncidentService(JdbcClient jdbc, Store store, TaskService tasks, AlertService alerts, RuleService rules,
                           SettingsService settings, RestClient robotClient,
                           @Value("${app.photo-dir}") String photoDir) {
        this.jdbc = jdbc;
        this.store = store;
        this.tasks = tasks;
        this.alerts = alerts;
        this.rules = rules;
        this.settings = settings;
        this.robot = robotClient;
        this.photoDir = Path.of(photoDir);
    }

    // ------------------------------------------------------------- 감지 보고 받기
    /**
     * 로봇의 감지 보고(S3). 비상이면 사건을 만들고(가까운 열린 사건이 있으면 거기에 붙인다), 경고면 경고만 연다.
     * 돌려주는 값: alertId, incidentId(없으면 null), duplicate.
     */
    public synchronized Map<String, Object> detect(JsonNode meta, byte[] image) {
        String map = meta.path("map").textValue();
        String detId = meta.path("detId").asText("");
        String grade = meta.path("grade").asText("");
        double x = meta.path("x").asDouble();
        double y = meta.path("y").asDouble();
        long robotId = meta.path("robotId").asLong();
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("detId", detId);
        ev.put("kind", meta.path("kind").asText("THERMAL"));
        ev.put("value", meta.hasNonNull("value") ? meta.path("value").asDouble() : null);
        ev.put("confidence", meta.hasNonNull("confidence") ? meta.path("confidence").asDouble() : null);
        ev.put("robotId", robotId);

        // 지도를 모르는 감지는 어느 좌표인지 알 수 없어 사건(묶기 · 출동)으로 넘기지 않는다. 대신 버리지 않고 경고로 남긴다
        if (("EMERGENCY".equals(grade) || "WARNING".equals(grade)) && (map == null || map.isBlank())) {
            return noMapDetected(robotId, detId, grade, x, y, ev, out);
        }

        if (!"EMERGENCY".equals(grade)) {
            if (!"WARNING".equals(grade)) {
                out.put("alertId", null);
                out.put("incidentId", null);
                out.put("duplicate", false);
                return out;            // 정상 · 판독 불가는 기록하지 않는다
            }
            return heatDetected(meta, image, map, detId, x, y, robotId, ev, out);
        }

        // 같은 감지(detId)로 만든 사건이 있는가. 로봇은 같은 것을 보는 동안 같은 ID 로 계속 보고한다.
        Long existing = null;
        Long reopenOf = null;
        var same = detId.isBlank() ? null : jdbc.sql("SELECT incident_id, state, closed_at FROM incident WHERE map = ? AND detected_by = ? AND det_id = ?")
                .params(map, robotId, detId).query().listOfRows().stream().findFirst().orElse(null);
        if (same != null) {
            long sameId = num(same.get("incident_id"));
            if (!CLOSED.contains(String.valueOf(same.get("state")))) {
                out.put("alertId", null);
                out.put("incidentId", sameId);
                out.put("duplicate", true);
                return out;                       // 열려 있는 그 사건이 처리 중이다
            }
            // 사람(또는 시스템)이 닫았는데 감지가 계속된다. 닫은 직후 잠깐은 넘어가고, 그 뒤에도 오면 새 사건으로 다시 연다.
            // 닫는 것은 기록을 닫는 것이지 실제 상황이 끝났다는 확인이 아니기 때문이다.
            long since = same.get("closed_at") == null ? Long.MAX_VALUE
                    : Duration.between(((java.sql.Timestamp) same.get("closed_at")).toInstant(), Instant.now()).toSeconds();
            if (since < settings.integer("incident.reopen_grace_sec")) {
                out.put("alertId", null);
                out.put("incidentId", sameId);
                out.put("duplicate", true);
                return out;
            }
            jdbc.sql("UPDATE incident SET det_id = left(det_id, 30) || ':closed:' || incident_id WHERE incident_id = ?").param(sameId).update();
            reopenOf = sameId;
            ev.put("reopenOf", sameId);
        }
        if (existing == null && reopenOf == null) {
            double r = settings.number("incident.merge_radius_m");
            existing = jdbc.sql("""
                            SELECT incident_id FROM incident
                            WHERE map = ? AND state NOT IN ('RESOLVED', 'DISMISSED') AND sqrt(power(x - ?, 2) + power(y - ?, 2)) <= ?
                            ORDER BY incident_id DESC LIMIT 1""").params(map, x, y, r).query(Long.class).optional().orElse(null);
            if (existing != null) {
                event(existing, "ROBOT", "DETECTION_REPEATED", ev, null);
            }
        }
        if (existing != null) {
            out.put("alertId", null);
            out.put("incidentId", existing);
            out.put("duplicate", true);
            return out;
        }

        String mode = "AUTO".equals(settings.text("launch.mode")) ? "AUTO" : "APPROVAL";
        long id = jdbc.sql("""
                        INSERT INTO incident (map, state, grade, x, y, pose_quality, detected_by, det_id, launch_mode)
                        VALUES (?, 'DETECTED', ?, ?, ?, ?, ?, ?, ?) RETURNING incident_id""")
                .params(map, grade, x, y, meta.hasNonNull("poseQuality") ? meta.path("poseQuality").asDouble() : null, robotId,
                        detId.isBlank() ? null : detId, mode).query(Long.class).single();
        if (image != null && image.length > 0) {
            saveImage(id, "detection", image);
        }
        event(id, "ROBOT", "DETECTED", ev, null);
        if (reopenOf != null) {
            event(id, "SYSTEM", "REOPENED", Map.of("previous", reopenOf,
                    "reason", "사건 #" + reopenOf + " 을 닫은 뒤에도 같은 감지가 계속되어 다시 엶"), null);
            event(reopenOf, "SYSTEM", "REOPENED_AS", Map.of("next", id), null);
        }
        long alertId = fireAlert(id, x, y, mode, reopenOf != null ? "닫은 뒤에도 감지가 계속됨(이전 사건 #" + reopenOf + ") · " : "", ev);
        log.info("사건 #{} 생성: ({}, {}) 모드 {}", id, x, y, mode);
        out.put("alertId", alertId);
        out.put("incidentId", id);
        out.put("duplicate", false);
        return out;
    }

    /**
     * 지도가 지정되지 않은 로봇의 감지(비상 · 경고): 사건을 만들지 않고 출동하지 않는다.
     * 화재 보고가 흔적 없이 사라지지 않도록 사람이 보는 경고(DETECTION_NO_MAP)로만 남긴다. 같은 로봇 · 같은 감지는 한 건으로 묶인다.
     */
    private Map<String, Object> noMapDetected(long robotId, String detId, String grade, double x, double y,
                                              Map<String, Object> ev, Map<String, Object> out) {
        String key = "nomap:" + robotId + ":" + (detId.isBlank() ? Math.round(x * 2) + ":" + Math.round(y * 2) : detId);
        long alertId = alerts.open(new AlertService.Draft("DETECTION_NO_MAP", grade, key,
                ("EMERGENCY".equals(grade) ? "화재" : "열원") + " 감지 · 로봇 #" + robotId + " 지도 미지정",
                String.format("로봇에 지도가 지정되지 않아 사건을 만들지 않고 출동하지 않음 · 위치 (%.1f, %.1f) · 관리 › 로봇에서 지도를 지정하세요", x, y),
                null, x, y, "robot", robotId, null, ev));
        log.warn("로봇 #{} 지도 미지정 감지({}): ({}, {}) → 경고 #{} 만 남김", robotId, grade, x, y, alertId);
        out.put("alertId", alertId);
        out.put("incidentId", null);
        out.put("duplicate", false);
        return out;
    }

    private long fireAlert(long id, double x, double y, String mode, String prefix, Map<String, ?> ev) {
        return alerts.open(new AlertService.Draft("FIRE_DETECTED", "EMERGENCY", "incident:" + id,
                "화재 감지 · 사건 #" + id, prefix + String.format("위치 (%.1f, %.1f) · 투척 %s", x, y, "AUTO".equals(mode) ? "자동" : "승인 후"),
                null, x, y, "incident", id, null, ev));
    }

    /**
     * 열원(경고) 감지: 그 자리에 열린 열원 경고가 있으면 이미 확인한 열원이라 다시 가지 않는다(경고는 다음 순찰에서 정상이면 풀린다).
     * 근처에 열린 사건이 있으면 그 사건에 붙인다. 아니면 열원 확인 사건(HEAT)을 만들어 로봇을 그 앞으로 보낸다.
     */
    private Map<String, Object> heatDetected(JsonNode meta, byte[] image, String map, String detId, double x, double y, long robotId,
                                             Map<String, Object> ev, Map<String, Object> out) {
        double r = settings.number("incident.merge_radius_m");
        Long open = openHeatAlertNear(map, x, y);
        if (open != null) {
            out.put("alertId", open);
            out.put("incidentId", null);
            out.put("duplicate", true);
            return out;
        }
        Long near = jdbc.sql("""
                        SELECT incident_id FROM incident
                        WHERE map = ? AND state NOT IN ('RESOLVED', 'DISMISSED') AND sqrt(power(x - ?, 2) + power(y - ?, 2)) <= ?
                        ORDER BY incident_id DESC LIMIT 1""").params(map, x, y, r).query(Long.class).optional().orElse(null);
        if (near != null) {
            out.put("alertId", null);
            out.put("incidentId", near);
            out.put("duplicate", true);
            return out;
        }
        if (!detId.isBlank()) {      // 같은 감지 ID 의 닫힌 사건이 있으면 그 ID 를 비켜 둔다(det_id 는 하나만)
            jdbc.sql("UPDATE incident SET det_id = left(det_id, 30) || ':closed:' || incident_id WHERE map = ? AND detected_by = ? AND det_id = ? AND state IN ('RESOLVED', 'DISMISSED')")
                    .params(map, robotId, detId).update();
        }
        String mode = "AUTO".equals(settings.text("launch.mode")) ? "AUTO" : "APPROVAL";
        long id = jdbc.sql("""
                        INSERT INTO incident (map, type, state, grade, x, y, pose_quality, detected_by, det_id, launch_mode)
                        VALUES (?, 'HEAT', 'DETECTED', 'WARNING', ?, ?, ?, ?, ?, ?) RETURNING incident_id""")
                .params(map, x, y, meta.hasNonNull("poseQuality") ? meta.path("poseQuality").asDouble() : null, robotId,
                        detId.isBlank() ? null : detId, mode).query(Long.class).single();
        if (image != null && image.length > 0) {
            saveImage(id, "detection", image);
        }
        event(id, "ROBOT", "DETECTED", ev, null);
        log.info("열원 확인 사건 #{} 생성: ({}, {})", id, x, y);
        out.put("alertId", null);
        out.put("incidentId", id);
        out.put("duplicate", false);
        return out;
    }

    /** (x, y) 가까이(incident.merge_radius_m)에 열린 열원 경고가 있으면 그 ID. */
    public Long openHeatAlertNear(String map, double x, double y) {
        return jdbc.sql("""
                        SELECT alert_id FROM alert WHERE map = ? AND type = 'HEAT_WARNING' AND state <> 'RESOLVED'
                        AND sqrt(power(x - ?, 2) + power(y - ?, 2)) <= ? ORDER BY alert_id DESC LIMIT 1""")
                .params(map, x, y, settings.number("incident.merge_radius_m")).query(Long.class).optional().orElse(null);
    }

    /** 순찰 감시가 그 자리를 정상으로 봤다: 가까운 열린 열원 경고를 푼다. 푼 개수. */
    public int resolveHeatNear(String map, double x, double y, String reason) {
        return jdbc.sql("""
                        UPDATE alert SET state = 'RESOLVED', resolved_by = 'SYSTEM', resolved_at = now(), updated_at = now(),
                                         comment = ?
                        WHERE map = ? AND type = 'HEAT_WARNING' AND state <> 'RESOLVED' AND sqrt(power(x - ?, 2) + power(y - ?, 2)) <= ?""")
                .params(reason, map, x, y, settings.number("incident.merge_radius_m")).update();
    }

    /** 순찰 감시(PatrolWatchService)가 연속으로 본 열원을 감지 보고로 넣는다. 로봇의 감지 보고와 같은 길로 간다. */
    public Map<String, Object> watchDetected(long robotId, String map, String grade, double x, double y, Double value, Double confidence,
                                             byte[] image) {
        var meta = om.createObjectNode();
        // 같은 자리(0.5m 격자) · 같은 등급이면 같은 감지 ID — 계속 보이는 동안 사건이 하나만 생긴다
        meta.put("map", map).put("detId", "watch-" + robotId + "-" + grade.toLowerCase() + "-" + Math.round(x * 2) + ":" + Math.round(y * 2))
                .put("kind", "THERMAL").put("grade", grade).put("x", x).put("y", y).put("robotId", robotId).put("poseQuality", 1.0);
        if (value != null) {
            meta.put("value", value);
        }
        if (confidence != null) {
            meta.put("confidence", confidence);
        }
        return detect(meta, image);
    }

    // ------------------------------------------------------------- 흐름(2초마다)
    @Scheduled(fixedDelay = 2000, initialDelay = 8000)
    public void tick() {
        for (Map<String, Object> inc : jdbc.sql("""
                SELECT * FROM incident WHERE state IN ('DETECTED', 'DISPATCHED', 'ARRIVED', 'AWAITING_APPROVAL',
                                                       'LAUNCHING', 'MONITORING') ORDER BY incident_id""").query().listOfRows()) {
            try {
                step(inc);
            } catch (Exception e) {
                log.warn("사건 #{} 처리 중 오류: {}", inc.get("incident_id"), e.toString());
            }
        }
        try {
            resumePatrols();
        } catch (Exception e) {
            log.warn("순찰 이어가기 오류: {}", e.toString());
        }
    }

    /**
     * 화재 · 열원 확인으로 멈췄던 순찰(점검 작업)을 사건이 끝나면(해결 · 오탐 · 실패) 남은 지점으로 다시 시작한다.
     * 남은 지점 = 그 작업의 지점 가운데 관측(사진 또는 촬영 불가)이 남지 않은 것. 로봇이 출동을 마치고 한가해질 때까지 기다린다.
     * 한 사건에 한 번만(PATROL_RESUMED · PATROL_RESUME_SKIPPED 기록).
     */
    private void resumePatrols() {
        for (var r : jdbc.sql("""
                SELECT i.incident_id, i.responder_id, (e.detail->>'taskId')::bigint AS task_id FROM incident i
                JOIN incident_event e ON e.incident_id = i.incident_id AND e.type = 'PREEMPTED'
                WHERE i.state IN ('RESOLVED', 'DISMISSED', 'FAILED') AND i.updated_at > now() - interval '30 minutes'
                  AND i.responder_id IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM incident_event x WHERE x.incident_id = i.incident_id
                                  AND x.type IN ('PATROL_RESUMED', 'PATROL_RESUME_SKIPPED'))
                ORDER BY i.incident_id""").query().listOfRows()) {
            long id = num(r.get("incident_id"));
            long taskId = num(r.get("task_id"));
            long robotId = num(r.get("responder_id"));
            JsonNode rb;
            try {
                rb = robot.get().uri("/internal/robots/{id}", robotId).retrieve().body(JsonNode.class);
            } catch (Exception e) {
                continue;
            }
            if (rb == null || rb.hasNonNull("estop")) continue;
            if (!settings.get("patrol.resume").asBoolean(true)) {
                event(id, "SYSTEM", "PATROL_RESUME_SKIPPED", Map.of("reason", "설정(patrol.resume)이 꺼져 있음"), null);
                continue;
            }
            if (!TaskService.TERMINAL.contains(String.valueOf(store.taskStatus(taskId)))) {
                continue;                       // 멈춘 작업이 아직 정리 중
            }
            boolean busy = jdbc.sql("""
                            SELECT count(*) FROM incident WHERE responder_id = ? AND state NOT IN ('RESOLVED', 'DISMISSED', 'FAILED')""")
                    .param(robotId).query(Long.class).single() > 0;
            if (busy) {
                continue;                       // 그 로봇이 다른 사건을 처리 중
            }
            if (!rb.path("connected").asBoolean() || (rb.hasNonNull("mission") && !rb.path("mission").isEmpty())) {
                continue;                   // 출동을 마무리하는 중(또는 연결 끊김) — 다음 틱에
            }
            List<Long> done = jdbc.sql("SELECT DISTINCT point_id FROM observation WHERE task_id = ?").param(taskId)
                    .query(Long.class).list();
            List<Long> left = new ArrayList<>();
            for (var p : store.taskPoints(taskId)) {
                long pid = num(p.get("point_id"));
                if (!done.contains(pid)) {
                    left.add(pid);
                }
            }
            if (left.isEmpty()) {
                event(id, "SYSTEM", "PATROL_RESUME_SKIPPED", Map.of("taskId", taskId, "reason", "남은 점검 지점이 없음"), null);
                continue;
            }
            try {
                var t = tasks.create(SYSTEM, robotId, left, "순찰 이어서 (사건 #" + id + " 뒤, 작업 #" + taskId + " 의 남은 지점)", null);
                long next = num(t.get("task_id"));
                event(id, "SYSTEM", "PATROL_RESUMED", Map.of("taskId", taskId, "nextTaskId", next, "points", left.size()), null);
                tasks.systemEvent(next, "RESUMED", Map.of("reason", "사건 #" + id + " 이 끝나 작업 #" + taskId + " 의 남은 지점을 이어서 점검"));
                log.info("사건 #{} 뒤 순찰 이어감: 작업 #{} → #{} ({}곳)", id, taskId, next, left.size());
            } catch (Exception e) {
                log.info("사건 #{} 뒤 순찰 이어가기 실패(다음 틱에 다시): {}", id, message(e));
            }
        }
    }

    private synchronized void step(Map<String, Object> stale) {
        long id = num(stale.get("incident_id"));
        Map<String, Object> inc = row(id);                 // 그 사이 사람이 닫았을 수 있다
        switch (String.valueOf(inc.get("state"))) {
            case "DETECTED" -> dispatch(id, inc);
            case "DISPATCHED" -> awaitArrival(id, inc);
            case "ARRIVED", "AWAITING_APPROVAL" -> {
                if (responseEnded(inc)) fail(id, responseEndReason(inc, "출동 작업이 끝나 대응을 중단했습니다"));
                else if ("ARRIVED".equals(inc.get("state"))) recheck(id, inc);
                else remind(id, inc);
            }
            case "LAUNCHING" -> awaitLaunch(id, inc);
            case "MONITORING" -> monitor(id, inc);
            default -> {
            }
        }
    }

    private record DispatchWait(Long robotId, boolean held, Duration paused) {
        boolean timedOut(Map<String, Object> inc) {
            Instant start = ((java.sql.Timestamp) inc.get("created_at")).toInstant();
            return Duration.between(start, Instant.now()).minus(paused).toSeconds() > DISPATCH_TIMEOUT.toSeconds();
        }
    }

    // responder_id를 쓰기 전에도 같은 로봇을 기다리고, 재시작 뒤에도 대기 시간을 뺀다.
    private DispatchWait dispatchWait(long id) {
        Long robotId = null;
        Instant start = null;
        Duration paused = Duration.ZERO;
        for (var e : jdbc.sql("""
                SELECT type, (detail->>'robotId')::bigint AS robot_id, occurred_at FROM incident_event
                WHERE incident_id = ? AND type IN ('ESTOP_HELD', 'ESTOP_RELEASED', 'DISPATCH_HELD') ORDER BY event_id""")
                .param(id).query().listOfRows()) {
            Instant at = ((java.sql.Timestamp) e.get("occurred_at")).toInstant();
            if ("ESTOP_HELD".equals(e.get("type"))) {
                robotId = num(e.get("robot_id"));
                start = at;
            } else {
                if (start != null) paused = paused.plus(Duration.between(start, at));
                start = null;
                // 해제 뒤에 기구가 없다고 확인된 경우에도 임시 선택만 푼다.
                if ("DISPATCH_HELD".equals(e.get("type")) && e.get("robot_id") != null) robotId = null;
            }
        }
        return new DispatchWait(robotId, start != null, paused);
    }

    private static boolean waitForEstop(JsonNode r) {
        JsonNode launcher = r.path("hasLauncher");
        return r.hasNonNull("estop") && (!launcher.isBoolean() || launcher.booleanValue());
    }

    private void holdDispatch(long id, long robotId) {
        event(id, "SYSTEM", "ESTOP_HELD", Map.of("robotId", robotId, "reason", "비상 정지 해제를 기다립니다"), null);
    }

    // 로봇 선택 뒤 회전이나 출동 요청을 보내는 사이에 정지된 경우도 다음 주기에 이어 간다.
    private boolean holdIfStopped(long id, long robotId) {
        JsonNode r;
        try {
            r = robot.get().uri("/internal/robots/{id}", robotId).retrieve().body(JsonNode.class);
        } catch (org.springframework.web.client.RestClientException e) {
            return false;
        }
        if (r == null || !waitForEstop(r)) return false;
        holdDispatch(id, robotId);
        return true;
    }

    /** DETECTED: 대응 로봇을 골라(점검 중이면 그 작업을 멈추고) 투척 위치로 보낸다. */
    private void dispatch(long id, Map<String, Object> inc) {
        String map = (String) inc.get("map");
        JsonNode robots;
        DispatchWait wait = dispatchWait(id);
        try { robots = robot.get().uri("/internal/robots").retrieve().body(JsonNode.class); }
        catch (org.springframework.web.client.RestClientException e) {
            robots = null;
        }
        if (wait.robotId() != null && robots != null) {
            for (JsonNode held : robots) {
                if (held.path("robotId").asLong() != wait.robotId()) continue;
                JsonNode launcher = held.path("hasLauncher");
                if (launcher.isBoolean() && !launcher.booleanValue()) {
                    event(id, "SYSTEM", "DISPATCH_HELD", Map.of("robotId", wait.robotId(),
                            "reason", "기다리던 로봇에 투척 기구가 없어 출동 가능한 로봇을 기다립니다"), null);
                    wait = dispatchWait(id);
                } else if (wait.held() && !waitForEstop(held)) {
                    event(id, "SYSTEM", "ESTOP_RELEASED", Map.of("robotId", wait.robotId()), null);
                    wait = dispatchWait(id);
                }
                break;
            }
        }
        if (wait.held()) return;  // 해제나 기구 없음을 확인하지 못했다.
        JsonNode r = chooseResponder(inc, wait.robotId(), robots);
        if (r != null && waitForEstop(r)) {
            holdDispatch(id, r.path("robotId").asLong());
            return;
        }
        if (r == null) {
            String reason = "같은 지도에서 투척 기구를 갖추고 출동 가능한 로봇이 없습니다 (지도 " + map + ")";
            if (!hasEvent(id, "DISPATCH_HELD"))
                event(id, "SYSTEM", "DISPATCH_HELD", Map.of("reason", reason), null);
            if (wait.timedOut(inc)) fail(id, reason);
            return;
        }
        long robotId = r.path("robotId").asLong();
        if (inc.get("responder_id") == null) {
            jdbc.sql("UPDATE incident SET responder_id = ?, updated_at = now() WHERE incident_id = ?").params(robotId, id).update();
        }
        if (r.hasNonNull("mission") && !r.path("mission").isEmpty()) {
            long busyTask = r.path("mission").path("missionId").asLong();
            if (!hasEvent(id, "PREEMPTED")) {
                String what = heat(inc) ? "열원 확인" : "화재 출동";
                event(id, "SYSTEM", "PREEMPTED", Map.of("taskId", busyTask, "reason", what + "을 위해 점검 작업을 멈춤"), null);
                try {
                    tasks.systemEvent(busyTask, "PREEMPTED", Map.of("reason", what + "(사건 #" + id + ")으로 중단"));
                    tasks.cancel(busyTask, SYSTEM);
                } catch (Exception e) {
                    log.info("사건 #{}: 작업 #{} 취소 요청 실패 {}", id, busyTask, e.toString());
                }
            }
            return;      // 멈출 때까지 기다린다
        }
        if (inc.get("task_id") == null && !locate(id, inc, robotId)) {
            return;      // 화재 위치를 재는 중(돌고 다음 틱에 다시 본다)
        }
        inc = row(id);   // 위치를 다시 쟀으면 자리가 바뀌었다
        double rangeM = (heat(inc) ? settings.number("heat.check_distance_m") : settings.number("launch.range_m")) + rangeAdjust(id);
        JsonNode cands;
        try {
            cands = robot.post().uri("/internal/robots/{id}/standoff", robotId).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("map", map, "targetX", inc.get("x"), "targetY", inc.get("y"),
                            "rangeM", rangeM,
                            "toleranceM", settings.number("launch.range_tolerance_m"), "max", 6))
                    .retrieve().body(JsonNode.class);
        } catch (Exception e) {
            if (holdIfStopped(id, robotId)) return;
            if (wait.timedOut(inc)) {
                fail(id, "투척 위치를 계산할 수 없습니다: " + message(e));
            }
            return;
        }
        JsonNode list = cands == null ? null : cands.path("candidates");
        if (list == null || !list.isArray() || list.isEmpty()) {
            fail(id, "투척 위치 후보가 없습니다(사거리 안에 설 자리가 없음)");
            return;
        }
        List<Map<String, Object>> wps = new ArrayList<>();
        int n = 0;
        for (JsonNode c : list) {
            wps.add(Map.of("pointId", 0, "code", "S" + (++n), "x", c.path("x").asDouble(), "y", c.path("y").asDouble(),
                    "yaw", c.path("yaw").asDouble(), "action", "HOLD"));
        }
        Long taskId = inc.get("task_id") == null ? null : (Long) num(inc.get("task_id"));
        if (taskId == null) {
            String what = heat(inc) ? "열원 확인" : "화재 출동";
            taskId = store.insertTask(robotId, r.path("code").asText(), 0, "system", what + " (사건 #" + id + ")", null, null);
            jdbc.sql("UPDATE inspection_task SET kind = 'RESPONSE', incident_id = ? WHERE task_id = ?").params(id, taskId).update();
            jdbc.sql("UPDATE incident SET task_id = ?, standoff = CAST(? AS jsonb), updated_at = now() WHERE incident_id = ?")
                    .params(taskId, list.toString(), id).update();
            tasks.systemEvent(taskId, "REQUESTED", Map.of("reason", what + " (사건 #" + id + ")"));
        }
        try {
            robot.post().uri("/internal/missions").contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("missionId", taskId, "robotId", robotId, "map", map, "kind", "RESPONSE", "waypoints", wps))
                    .retrieve().toBodilessEntity();
        } catch (Exception e) {
            if (holdIfStopped(id, robotId)) return;
            if (wait.timedOut(inc)) {
                tasks.systemEvent(taskId, "DISPATCH_FAILED", Map.of("reason", message(e)));
                tasks.applyStatus(taskId, "DISPATCH_FAILED", message(e));
                fail(id, "로봇에 출동을 전달하지 못했습니다: " + message(e));
            }
            return;      // 로봇이 아직 바쁘다(직전 작업 정리 중 등) — 다음 틱에 같은 ID 로 다시 보낸다
        }
        state(id, "DISPATCHED");
        event(id, "SYSTEM", "DISPATCHED", Map.of("robotId", robotId, "robotCode", r.path("code").asText(), "taskId", taskId,
                "candidates", wps.size()), null);
    }

    /**
     * 화재 위치 재기(출동 전, 감지한 로봇이 멈춘 뒤): 순찰 중 사진은 로봇이 움직이거나 도는 중이라 사진과 위치의 시각이 어긋나
     * 열원 자리가 수십 cm 틀릴 수 있다. 그래서 멈춘 채로
     *  1) 열화상 판이 사진 가운데(조준 허용 각도 안)에 오도록 제자리에서 돈다(판이 안 보이면 감지 자리 쪽 → 왼쪽 → 오른쪽으로 찾는다).
     *  2) 그 방향으로 지도에서 벽을 찾아 열원 자리를 다시 정하고,
     *  3) 같은 방향의 라이다 거리와 지도 벽까지 거리의 차이(지도 · 위치 추정 오차)를 사거리 보정으로 남긴다(LOCATED.rangeAdjustM).
     * 다 끝났거나 할 수 없으면 true(출동으로 넘어간다), 돌았으면 false(다음 틱에 다시 본다).
     */
    private boolean locate(long id, Map<String, Object> inc, long robotId) {
        if (hasEvent(id, "LOCATED") || hasEvent(id, "LOCATE_SKIPPED")) {
            return true;
        }
        Object by = inc.get("detected_by");
        if (by == null || num(by) != robotId) {
            event(id, "SYSTEM", "LOCATE_SKIPPED", Map.of("reason", "출동 로봇이 감지한 로봇이 아님 — 감지 자리 그대로"), null);
            return true;
        }
        String map = (String) inc.get("map");
        int turns = countEvents(id, "LOCATE_TURNED");
        ResponseEntity<byte[]> snap;
        try {
            snap = robot.get().uri("/internal/robots/{id}/snapshot", robotId).retrieve().toEntity(byte[].class);
        } catch (Exception e) {
            return skipLocate(id, "사진을 받지 못함: " + message(e));
        }
        String pose = snap.getHeaders().getFirst("X-Pose");
        byte[] img = snap.getBody();
        if (pose == null || img == null || img.length == 0) {
            return skipLocate(id, "사진 또는 로봇 위치를 모름");
        }
        String[] p = pose.split(",");
        double rx = Double.parseDouble(p[0]);
        double ry = Double.parseDouble(p[1]);
        double ryaw = Double.parseDouble(p[2]);
        JsonNode cfg = settings.get("detect.thermal");
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("ruleId", 0);
        rule.put("name", "화재 위치 재기");
        rule.put("kind", "THERMAL");
        rule.put("params", cfg.path("params"));
        rule.put("regions", Map.of());
        rule.put("grading", cfg.path("grading"));
        JsonNode res;
        try {
            res = rules.check(img, List.of(rule), "INSPECTOR").path("results").path(0);
        } catch (Exception e) {
            return skipLocate(id, "판독 실패: " + message(e));
        }
        JsonNode bbox = res.path("located").path("bbox");
        if (!bbox.isArray() || bbox.size() != 4) {
            if (turns >= 3) {
                return skipLocate(id, "멈춘 뒤 판을 다시 찾지 못함 — 감지 자리 그대로");
            }
            // 감지 자리 쪽을 먼저 보고, 그래도 없으면 왼쪽 20°, 오른쪽 20°
            double delta = turns == 0
                    ? Math.toDegrees(Math.atan2(Math.sin(Math.atan2(num2(inc.get("y")) - ry, num2(inc.get("x")) - rx) - ryaw),
                    Math.cos(Math.atan2(num2(inc.get("y")) - ry, num2(inc.get("x")) - rx) - ryaw)))
                    : turns == 1 ? 20 : -40;
            return turnToLocate(id, robotId, delta, "판이 안 보여 찾는 중");
        }
        double cx = (bbox.get(0).asDouble() + bbox.get(2).asDouble()) / 2;
        double bearing = (0.5 - cx) * settings.number("camera.hfov_deg");          // 카메라 기준, 왼쪽이 +
        if (Math.abs(bearing) > settings.number("launch.aim_tolerance_deg") && turns < 4) {
            return turnToLocate(id, robotId, bearing, "판을 가운데로");
        }
        double angle = ryaw + Math.toRadians(bearing);
        JsonNode hit;
        Double lidar;
        try {
            hit = robot.post().uri("/internal/robots/{id}/raycast", robotId).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("map", map, "x", rx, "y", ry, "angleRad", angle, "maxM", 6.0)).retrieve().body(JsonNode.class);
            JsonNode rg = robot.get().uri("/internal/robots/{id}/range?angleDeg={a}", robotId, bearing).retrieve().body(JsonNode.class);
            lidar = rg != null && rg.path("rangeM").isNumber() ? rg.path("rangeM").asDouble() : null;
        } catch (Exception e) {
            return skipLocate(id, "벽 · 라이다 거리를 재지 못함: " + message(e));
        }
        if (hit == null || !hit.path("hit").isObject()) {
            return skipLocate(id, "그 방향으로 지도에 벽이 없음 — 감지 자리 그대로");
        }
        double nx = Math.round(hit.path("hit").path("x").asDouble() * 100) / 100.0;
        double ny = Math.round(hit.path("hit").path("y").asDouble() * 100) / 100.0;
        double mapM = hit.path("hit").path("distanceM").asDouble();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("from", List.of(inc.get("x"), inc.get("y")));
        d.put("x", nx);
        d.put("y", ny);
        d.put("bearingDeg", Math.round(bearing * 10) / 10.0);
        d.put("grade", res.path("grade").asText("UNKNOWN"));
        d.put("mapM", Math.round(mapM * 1000) / 1000.0);
        double adjust = 0;
        if (lidar != null) {
            d.put("lidarM", Math.round(lidar * 1000) / 1000.0);
            // 지도 벽까지 거리 - 실제(라이다) 거리. 지도 벽이 실제보다 가까이 그려져 있으면 음수 → 그만큼 사거리를 줄여야 실제 거리가 맞는다
            double diff = mapM - lidar;
            if (Math.abs(diff) <= 0.4) {
                adjust = Math.round(diff * 1000) / 1000.0;
            } else {
                d.put("note", "라이다와 지도 거리가 너무 달라(다른 물체가 가렸을 수 있음) 사거리 보정은 하지 않음");
            }
        } else {
            d.put("note", "라이다 거리를 모름 — 사거리 보정 없음");
        }
        d.put("rangeAdjustM", adjust);
        jdbc.sql("UPDATE incident SET x = ?, y = ?, updated_at = now() WHERE incident_id = ?").params(nx, ny, id).update();
        event(id, "SYSTEM", "LOCATED", d, null);
        log.info("사건 #{} 위치 다시 잼: {} → ({}, {}) 라이다 {} 지도 {} 보정 {}", id, d.get("from"), nx, ny, lidar, mapM, adjust);
        return true;
    }

    private boolean turnToLocate(long id, long robotId, double deltaDeg, String why) {
        try {
            JsonNode t = robot.post().uri("/internal/robots/{id}/turn", robotId).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("deltaDeg", deltaDeg)).retrieve().body(JsonNode.class);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("reason", why);
            d.put("deltaDeg", Math.round(deltaDeg * 10) / 10.0);
            d.put("turnedDeg", Math.round(Math.toDegrees(t == null ? 0 : t.path("turnedRad").asDouble()) * 10) / 10.0);
            if (t != null && t.path("stopReason").isTextual()) {
                d.put("stopReason", t.path("stopReason").asText());
            }
            event(id, "SYSTEM", "LOCATE_TURNED", d, null);
            return false;
        } catch (Exception e) {
            if (holdIfStopped(id, robotId)) return false;
            return skipLocate(id, "제자리 회전 실패: " + message(e));
        }
    }

    private boolean skipLocate(long id, String reason) {
        event(id, "SYSTEM", "LOCATE_SKIPPED", Map.of("reason", reason), null);
        return true;
    }

    /**
     * 투척 기구가 카메라 옆(왼쪽 +)에 달려 있으면, 판을 카메라 가운데에 둔 뒤 기구가 판을 향하도록 더 돌아야 하는 각도(°, 오른쪽으로).
     * 사거리만큼 떨어져 선다고 보고 atan(옆 거리 / 사거리).
     */
    private double launcherOffsetDeg() {
        double offset = settings.number("launch.offset_lateral_m");
        return offset == 0 ? 0 : Math.toDegrees(Math.atan2(offset, Math.max(0.3, settings.number("launch.range_m"))));
    }

    /** 화재 위치를 잴 때 남긴 사거리 보정(m). 없으면 0. */
    private double rangeAdjust(long id) {
        return jdbc.sql("""
                        SELECT (detail->>'rangeAdjustM')::float8 FROM incident_event
                        WHERE incident_id = ? AND type = 'LOCATED' ORDER BY event_id DESC LIMIT 1""")
                .param(id).query(Double.class).optional().orElse(0.0);
    }

    private int countEvents(long id, String type) {
        return jdbc.sql("SELECT count(*) FROM incident_event WHERE incident_id = ? AND type = ?").params(id, type)
                .query(Long.class).single().intValue();
    }

    private static double num2(Object o) {
        return ((Number) o).doubleValue();
    }

    /** 화재·열원 확인 모두 투척 기구가 필요하다. 지정이 없으면 한가한 로봇을 우선한다. */
    private JsonNode chooseResponder(Map<String, Object> inc, Long heldRobot, JsonNode list) {
        String map = (String) inc.get("map");
        if (list == null || map == null || map.isBlank()) return null;
        Long requested = heldRobot != null ? heldRobot : num(inc.get("responder_id"));
        JsonNode configured = settings.get("incident.responder_robot_id");
        if (requested == null && configured.isNumber()) requested = configured.asLong();
        JsonNode busy = null;
        for (JsonNode r : list) {
            if (requested != null && requested != r.path("robotId").asLong()) continue;
            if (!map.equals(r.path("map").textValue()) || !"ROSBRIDGE".equals(r.path("adapterType").asText())) continue;
            // 지정했거나 이미 기다리던 로봇만 기구 확인 전에도 비상 정지 해제를 기다린다.
            if (requested != null && waitForEstop(r)) return r;
            if (!r.path("hasLauncher").booleanValue()) continue;
            if (!r.path("enabled").asBoolean() || !r.path("connected").asBoolean()) continue;
            if (!r.hasNonNull("mission") || r.path("mission").isEmpty()) return r;
            if (busy == null) busy = r;
        }
        return busy;
    }

    /** DISPATCHED: 로봇이 투척 위치에 도착해 기다린다고(HOLDING) 알릴 때까지. */
    private void awaitArrival(long id, Map<String, Object> inc) {
        long taskId = num(inc.get("task_id"));
        if (taskHasEvent(taskId, "HOLDING")) {
            state(id, "ARRIVED");
            event(id, "ROBOT", "ARRIVED", Map.of("taskId", taskId), null);
            return;
        }
        String st = store.taskStatus(taskId);
        if (st != null && TaskService.TERMINAL.contains(st)) {
            var t = store.task(taskId).orElse(Map.of());
            fail(id, "출동 실패: " + (t.get("status_reason") == null ? st : t.get("status_reason")));
        }
    }

    /** ARRIVED: 로봇 카메라로 다시 본다. 결과와 투척 모드로 다음을 정한다. */
    private void recheck(long id, Map<String, Object> inc) {
        if (heat(inc)) {
            heatCheck(id, inc);
            return;
        }
        long robotId = num(inc.get("responder_id"));
        JsonNode prev = json(inc.get("recheck"));
        int attempt = prev.path("attempt").asInt(0) + 1;
        Map<String, Object> res = look(id, robotId, "recheck");
        res.put("attempt", attempt);
        int aimTries = prev.path("aimTries").asInt(0);
        res.put("aimTries", aimTries);
        int searchTries = prev.path("searchTries").asInt(0);
        res.put("searchTries", searchTries);
        int distTries = prev.path("distTries").asInt(0);
        res.put("distTries", distTries);
        boolean offsetDone = prev.path("offsetApplied").asBoolean(false);
        res.put("offsetApplied", offsetDone);
        int offsetChecks = prev.path("offsetChecks").asInt(0);
        res.put("offsetChecks", offsetChecks);
        for (String k : List.of("centeredGrade", "centeredWidth", "lidarM")) {
            if (prev.has(k) && !res.containsKey(k)) {
                res.put(k, k.equals("centeredGrade") ? prev.path(k).asText() : prev.path(k).asDouble());
            }
        }
        saveRecheck(id, res);
        String grade = String.valueOf(res.get("grade"));
        int max = Math.max(1, settings.integer("launch.search_steps"));
        boolean found = res.get("bbox") != null;
        boolean aimed;
        if (!offsetDone) {
            // 1) 조준 보정: 열원은 보이는데 사진 가운데에서 벗어나 있으면(도착 방향 오차) 제자리에서 그만큼 돌리고 다시 본다. 최대 3번.
            //    판이 사진 끝에 잘려 보이면(감지 자리가 조금 어긋나 다른 쪽을 보고 섰다) 정상으로 읽혀도 그쪽으로 돌려 다시 본다
            boolean hot = "EMERGENCY".equals(grade) || "WARNING".equals(grade);
            if (aimTries < 3 && (hot || Boolean.TRUE.equals(res.get("cut"))) && aim(id, inc, res, aimTries)) {
                return;          // 다음 틱에 다시 본다
            }
            // 2) 판이 사진에 아예 없으면(감지 자리가 틀려 엉뚱한 쪽을 보고 섰다) 두 번 본 뒤 왼쪽 15° → 오른쪽 15° 로 돌려 찾는다
            if (!found && attempt >= Math.min(2, max) && searchTries < 2 && search(id, inc, res, searchTries == 0 ? 15 : -30)) {
                return;
            }
            if (!hot && attempt < max) {
                return;          // 아직 안 보인다 — 다음 틱에 다시 본다
            }
            aimed = Boolean.TRUE.equals(res.get("aimed"));
            if (hot && aimed) {
                // 3) 거리 맞추기: 주행의 도착 허용 오차(0.12m)만큼 어긋나 섰을 수 있다. 판 방향 라이다 거리를 재서
                //    (사거리 + 열원 자리를 벽에서 당긴 0.1m)와 3cm 넘게 다르면 앞뒤로 곧게 움직이고 다시 본다. 최대 2번
                Double lidar = lidarAt(robotId, ((Number) res.get("bearingDeg")).doubleValue());
                if (lidar != null) {
                    res.put("lidarM", Math.round(lidar * 1000) / 1000.0);
                    double want = settings.number("launch.range_m") + FIRE_POINT_BACK_M;
                    if (Math.abs(lidar - want) > 0.03 && distTries < 2) {
                        if (advance(id, inc, res, lidar - want, lidar, want)) {
                            return;
                        }
                    }
                }
                // 4) 판을 가운데에 둔 채로 투척 기구가 카메라 옆에 달린 만큼 정해진 각도로 돈다. 다음 틱에 사진으로 확인한다
                double off = launcherOffsetDeg();
                if (off != 0) {
                    JsonNode bb = (JsonNode) res.get("bbox");
                    res.put("centeredGrade", grade);
                    res.put("centeredWidth", bb.get(2).asDouble() - bb.get(0).asDouble());
                    JsonNode turned = turnMission(id, inc, -off, "AIM_OFFSET", "투척 기구가 카메라 옆에 달린 만큼 더 돎");
                    if (turned != null) {
                        res.put("offsetApplied", true);
                        res.put("attempt", 0);
                        saveRecheck(id, res);
                        return;
                    }
                    // 회전 실패 시 회전 전 사진으로 계산한 기구 기준 오차를 남긴다.
                    double err = ((Number) res.get("bearingDeg")).doubleValue() - off;
                    double rounded = Math.round(err * 10) / 10.0;
                    res.put("launcherBearingDeg", rounded);
                    res.put("bearingDeg", rounded);
                    aimed = false;
                    res.put("aimed", aimed);
                }
            }
        } else {
            // 5) 투척 기구 쪽으로 돈 뒤 확인: 판이 카메라 기준 (보정 각도)만큼 왼쪽에 보여야 한다. 판이 사진 끝에 잘려 있으면
            //    잘리지 않은 쪽 끝과 가운데 맞출 때 잰 판 폭으로 가운데를 계산한다. 1° 넘게 틀리면 그만큼 다시 돈다(최대 2번)
            grade = String.valueOf(res.getOrDefault("centeredGrade", grade));
            res.put("photoGrade", res.get("grade"));
            res.put("grade", grade);
            found = true;
            aimed = true;
            JsonNode bb = res.get("bbox") instanceof JsonNode n ? n : null;
            if (bb != null) {
                double x0 = bb.get(0).asDouble();
                double x1 = bb.get(2).asDouble();
                double w = ((Number) res.getOrDefault("centeredWidth", x1 - x0)).doubleValue();
                double cx = x0 < 0.02 && x1 < 0.98 ? x1 - w / 2 : x1 > 0.98 && x0 > 0.02 ? x0 + w / 2 : (x0 + x1) / 2;
                double off = launcherOffsetDeg();
                double err = (0.5 - cx) * settings.number("camera.hfov_deg") - off;      // + = 판이 기구 방향보다 왼쪽
                res.put("launcherBearingDeg", Math.round(err * 10) / 10.0);
                res.put("bearingDeg", Math.round(err * 10) / 10.0);
                if (Math.abs(err) > 1.0 && offsetChecks < 2) {
                    if (turnMission(id, inc, err, "AIM_OFFSET_CORRECTED", "투척 기구 방향 확인: 판이 " + Math.round(err * 10) / 10.0 + "° 벗어나 다시 돎") != null) {
                        res.put("offsetChecks", offsetChecks + 1);
                        saveRecheck(id, res);
                        return;
                    }
                }
                aimed = Math.abs(err) <= settings.number("launch.aim_tolerance_deg");
            } else {
                res.put("note", "투척 기구 쪽으로 돈 뒤 판이 사진 밖 — 사진으로 확인하지 못함(정해진 각도만큼 돈 그대로)");
            }
            res.put("aimed", aimed);
        }
        Double lidarNow = lidarAt(robotId, 0);
        if (lidarNow != null) {
            res.put("lidarAheadM", Math.round(lidarNow * 1000) / 1000.0);    // 쏘는 방향(로봇 정면)의 거리: 기록용
        }
        saveRecheck(id, res);
        if (responseEnded(inc)) {
            fail(id, responseEndReason(inc, "재판독 중 출동 작업이 끝났습니다"));
            return;
        }
        event(id, "SYSTEM", "RECHECKED", res, null);
        if ("NORMAL".equals(grade)) {
            close(id, "DISMISSED", "SYSTEM", "도착 후 재판독이 정상(열원 없음) — 오탐으로 닫음");
            return;
        }
        boolean auto = "AUTO".equals(inc.get("launch_mode"));
        boolean directionConfirmed = res.get("bearingDeg") instanceof Number;
        if (auto && "EMERGENCY".equals(grade) && aimed && directionConfirmed) {
            launch(id, "SYSTEM", "자동 투척: 재판독 비상 확인");
            return;
        }
        // 조준이 안 된 채로 승인을 묻게 되면 그 사실을 사유에 크게 남긴다(승인하면 지금 방향으로 던진다)
        String warn = !found ? "대상을 찾지 못함 — 조준 안 됨, 승인하면 지금 방향으로 던짐"
                : !directionConfirmed ? "투척 방향을 사진으로 확인하지 못함 — 승인하면 지금 방향으로 던짐"
                : !aimed ? String.format("조준 범위 밖(%.1f°) — 승인하면 지금 방향으로 던짐", ((Number) res.get("bearingDeg")).doubleValue())
                : null;
        String why;
        if (!auto) {
            why = warn == null ? "승인 모드" : "주의: " + warn;
        } else {
            List<String> reasons = new ArrayList<>();
            if (!"EMERGENCY".equals(grade)) {
                reasons.add("자동 투척 조건 미달: 재판독이 비상이 아님(" + RuleService.GRADE_KO.getOrDefault(grade, grade) + ")");
            } else if (!aimed && found && directionConfirmed) {
                reasons.add("자동 투척 조건 미달: 대상이 조준 범위 밖");
            }
            if (warn != null) reasons.add(warn);
            why = String.join(" · ", reasons);
        }
        state(id, "AWAITING_APPROVAL");
        event(id, "SYSTEM", "APPROVAL_REQUESTED", Map.of("reason", why), null);
        jdbc.sql("UPDATE alert SET detail = ?, state = 'OPEN', updated_at = now() WHERE dedup_key = ? AND state <> 'RESOLVED'")
                .params("투척 승인 대기 · " + why, "incident:" + id).update();
    }

    /**
     * ARRIVED(열원 확인): 열원 앞에서 heat.check_looks 번(틱마다, 약 2초 간격) 찍어 본다. 가장 많이 나온 등급(같으면 높은 쪽)으로 정한다.
     * 화재가 두 번 보이면 바로 화재로 올린다. 판을 찾지 못한 사진(판독 불가)은 세지 않는다.
     */
    private void heatCheck(long id, Map<String, Object> inc) {
        long robotId = num(inc.get("responder_id"));
        JsonNode prev = json(inc.get("recheck"));
        List<String> looks = new ArrayList<>();
        prev.path("looks").forEach(g -> looks.add(g.asText()));
        Map<String, Object> res = look(id, robotId, "recheck");
        int aimTries = prev.path("aimTries").asInt(0);
        res.put("aimTries", aimTries);
        res.put("looks", looks);
        // 판이 정면에서 벗어나 있으면 먼저 돌려서 본다(이 사진은 세지 않는다). 최대 2번
        if (aimTries < 2 && aim(id, inc, res, aimTries)) {
            return;
        }
        String grade = String.valueOf(res.get("grade"));
        looks.add(grade);
        res.put("looks", looks);
        res.put("attempt", looks.size());
        jdbc.sql("UPDATE incident SET recheck = CAST(? AS jsonb), updated_at = now() WHERE incident_id = ?")
                .params(text(res), id).update();
        long fire = looks.stream().filter("EMERGENCY"::equals).count();
        long warn = looks.stream().filter("WARNING"::equals).count();
        long normal = looks.stream().filter("NORMAL"::equals).count();
        if (fire < 2 && looks.size() < Math.max(1, settings.integer("heat.check_looks"))) {
            return;                              // 다음 틱에 한 번 더 찍는다
        }
        String result = fire >= 2 || (fire > 0 && fire >= warn && fire >= normal) ? "EMERGENCY"
                : warn > 0 && warn >= normal ? "WARNING" : normal > 0 ? "NORMAL" : "UNKNOWN";
        Map<String, Object> summary = new LinkedHashMap<>(res);
        summary.put("result", result);
        if (responseEnded(inc)) {
            fail(id, responseEndReason(inc, "열원 확인 중 출동 작업이 끝났습니다"));
            return;
        }
        event(id, "SYSTEM", "HEAT_CHECKED", summary, null);
        double x = ((Number) inc.get("x")).doubleValue();
        double y = ((Number) inc.get("y")).doubleValue();
        switch (result) {
            case "EMERGENCY" -> {
                // 화재로 커졌다: 화재 사건으로 올리고(투척 위치에 이미 서 있다) 재판독 · 투척 흐름을 이어 간다
                jdbc.sql("UPDATE incident SET type = 'FIRE', grade = 'EMERGENCY', recheck = NULL, updated_at = now() WHERE incident_id = ?")
                        .param(id).update();
                event(id, "SYSTEM", "ESCALATED", Map.of("reason", "열원 확인 중 화재(비상)로 보임 — 화재 대응으로 넘김"), null);
                fireAlert(id, x, y, String.valueOf(inc.get("launch_mode")), "열원 확인 중 화재로 커짐 · ", Map.of("incidentId", id));
            }
            case "WARNING" -> {
                alerts.open(new AlertService.Draft("HEAT_WARNING", "WARNING", "heat:" + inc.get("map") + ":" + Math.round(x * 2) + ":" + Math.round(y * 2),
                        "열원 감지 (경고)", "열원 확인 · " + res.getOrDefault("reason", "") + String.format(" · 위치 (%.1f, %.1f)", x, y),
                        null, x, y, "incident", id, null, summary));
                close(id, "RESOLVED", "SYSTEM", "열원 확인: 과열(경고) — 사진과 함께 경고를 엶");
            }
            case "NORMAL" -> close(id, "DISMISSED", "SYSTEM", "열원 확인: 가 보니 정상 — 기록만 남김");
            default -> close(id, "DISMISSED", "SYSTEM", "열원 확인: 사진에서 열화상 판을 찾지 못함 — 기록만 남김");
        }
    }

    private static final double FIRE_POINT_BACK_M = 0.1;   // 열원 자리를 벽에서 로봇 쪽으로 당긴 거리(robot-service Standoff.RAY_BACK)

    private void saveRecheck(long id, Map<String, Object> res) {
        jdbc.sql("UPDATE incident SET recheck = CAST(? AS jsonb), updated_at = now() WHERE incident_id = ?").params(text(res), id).update();
    }

    /** 로봇 정면 기준 angleDeg 방향(+ = 왼쪽)의 라이다 거리. 모르면 null. */
    private Double lidarAt(long robotId, double angleDeg) {
        try {
            JsonNode rg = robot.get().uri("/internal/robots/{id}/range?angleDeg={a}", robotId, angleDeg).retrieve().body(JsonNode.class);
            return rg != null && rg.path("rangeM").isNumber() ? rg.path("rangeM").asDouble() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 출동 미션을 제자리에서 deltaDeg 만큼 돌리고 사건 기록(type)을 남긴다. 실패하면 null. */
    private JsonNode turnMission(long id, Map<String, Object> inc, double deltaDeg, String type, String reason) {
        try {
            JsonNode turned = robot.post().uri("/internal/missions/{id}/aim", num(inc.get("task_id")))
                    .contentType(MediaType.APPLICATION_JSON).body(Map.of("deltaDeg", deltaDeg)).retrieve().body(JsonNode.class);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("reason", reason);
            d.put("deltaDeg", Math.round(deltaDeg * 10) / 10.0);
            d.put("turnedDeg", Math.round(Math.toDegrees(turned == null ? 0 : turned.path("turnedRad").asDouble()) * 10) / 10.0);
            if (turned != null && turned.path("stopReason").isTextual()) {
                d.put("stopReason", turned.path("stopReason").asText());
            }
            event(id, "SYSTEM", type, d, null);
            return turned == null ? om.createObjectNode() : turned;
        } catch (Exception e) {
            event(id, "SYSTEM", "AIM_FAILED", Map.of("reason", reason + " 실패: " + message(e)), null);
            return null;
        }
    }

    /** 거리 맞추기: 출동 미션을 정면으로 deltaM 만큼 곧게 움직인다. 움직였으면 true(다음 틱에 다시 본다). */
    private boolean advance(long id, Map<String, Object> inc, Map<String, Object> res, double deltaM, double lidar, double want) {
        int tries = ((Number) res.get("distTries")).intValue();
        res.put("distTries", tries + 1);
        try {
            JsonNode moved = robot.post().uri("/internal/missions/{id}/advance", num(inc.get("task_id")))
                    .contentType(MediaType.APPLICATION_JSON).body(Map.of("deltaM", deltaM)).retrieve().body(JsonNode.class);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("lidarM", Math.round(lidar * 1000) / 1000.0);
            d.put("wantM", Math.round(want * 1000) / 1000.0);
            d.put("deltaM", Math.round(deltaM * 1000) / 1000.0);
            d.put("movedM", moved == null ? 0 : moved.path("movedM").asDouble());
            if (moved != null && moved.path("stopReason").isTextual()) {
                d.put("stopReason", moved.path("stopReason").asText());
            }
            event(id, "SYSTEM", "DISTANCE_CORRECTED", d, null);
            saveRecheck(id, res);
            return true;
        } catch (Exception e) {
            event(id, "SYSTEM", "DISTANCE_FAILED", Map.of("reason", message(e)), null);
            saveRecheck(id, res);
            return false;
        }
    }

    /** 도착 후 판이 안 보일 때 제자리에서 deltaDeg 만큼 돌려 찾는다. 돌렸으면 true(재판독 횟수를 처음부터 다시 센다). */
    private boolean search(long id, Map<String, Object> inc, Map<String, Object> res, double deltaDeg) {
        int tries = ((Number) res.get("searchTries")).intValue();
        try {
            JsonNode turned = robot.post().uri("/internal/missions/{id}/aim", num(inc.get("task_id")))
                    .contentType(MediaType.APPLICATION_JSON).body(Map.of("deltaDeg", deltaDeg)).retrieve().body(JsonNode.class);
            res.put("searchTries", tries + 1);
            res.put("attempt", 0);
            jdbc.sql("UPDATE incident SET recheck = CAST(? AS jsonb) WHERE incident_id = ?").params(text(res), id).update();
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("reason", "도착 후 판이 안 보여 둘러봄");
            detail.put("deltaDeg", deltaDeg);
            detail.put("turnedDeg", Math.round(Math.toDegrees(turned == null ? 0 : turned.path("turnedRad").asDouble()) * 10) / 10.0);
            event(id, "SYSTEM", "SEARCH_TURNED", detail, null);
            return true;
        } catch (Exception e) {
            res.put("searchTries", 2);
            event(id, "SYSTEM", "SEARCH_FAILED", Map.of("reason", message(e)), null);
            return false;
        }
    }

    /** 사진 속 판이 정면에서 벗어나 있으면 그만큼 제자리에서 돌린다(S2 aim). 돌렸으면 true(다음 틱에 다시 본다). */
    private boolean aim(long id, Map<String, Object> inc, Map<String, Object> res, int aimTries) {
        if (res.get("bearingDeg") == null || Boolean.TRUE.equals(res.get("aimed"))) {
            return false;
        }
        double bearing = ((Number) res.get("bearingDeg")).doubleValue();
        try {
            JsonNode turned = robot.post().uri("/internal/missions/{id}/aim", num(inc.get("task_id")))
                    .contentType(MediaType.APPLICATION_JSON).body(Map.of("deltaDeg", bearing)).retrieve().body(JsonNode.class);
            res.put("aimTries", aimTries + 1);
            jdbc.sql("UPDATE incident SET recheck = CAST(? AS jsonb) WHERE incident_id = ?").params(text(res), id).update();
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("bearingDeg", bearing);
            detail.put("turnedDeg", Math.round(Math.toDegrees(turned == null ? 0 : turned.path("turnedRad").asDouble()) * 10) / 10.0);
            if (turned != null && turned.path("stopReason").isTextual()) {
                detail.put("stopReason", turned.path("stopReason").asText());
            }
            event(id, "SYSTEM", "AIM_CORRECTED", detail, null);
            return true;
        } catch (Exception e) {
            event(id, "SYSTEM", "AIM_FAILED", Map.of("reason", message(e)), null);
            return false;
        }
    }

    private static boolean heat(Map<String, Object> inc) {
        return "HEAT".equals(String.valueOf(inc.get("type")));
    }

    /** 로봇의 지금 사진을 받아 열화상 판독(C2)한다. 돌려주는 값: grade, value, bearingDeg, aimed, reason. */
    private Map<String, Object> look(long id, long robotId, String imageKind) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("grade", "UNKNOWN");
        out.put("at", Instant.now().toString());
        try {
            ResponseEntity<byte[]> snap = robot.get().uri("/internal/robots/{id}/snapshot", robotId).retrieve().toEntity(byte[].class);
            byte[] img = snap.getBody();
            if (img == null || img.length == 0) {
                out.put("reason", "사진을 받지 못함");
                return out;
            }
            saveImage(id, imageKind, img);
            JsonNode cfg = settings.get("detect.thermal");
            Map<String, Object> rule = new LinkedHashMap<>();
            rule.put("ruleId", 0);
            rule.put("name", "화재 재판독");
            rule.put("kind", "THERMAL");
            rule.put("params", cfg.path("params"));
            rule.put("regions", Map.of());
            rule.put("grading", cfg.path("grading"));
            JsonNode res = rules.check(img, List.of(rule), "INSPECTOR").path("results").path(0);
            out.put("grade", res.path("grade").asText("UNKNOWN"));
            if (res.path("value").isNumber()) {
                out.put("value", res.path("value").asDouble());
            }
            out.put("reason", res.path("reason").asText(""));
            JsonNode bbox = res.path("located").path("bbox");
            if (bbox.isArray() && bbox.size() == 4) {
                out.put("bbox", bbox);
                // 화면 가운데에서 벗어난 정도 → 각도. 왼쪽이 +
                double cx = (bbox.get(0).asDouble() + bbox.get(2).asDouble()) / 2;
                // 카메라 기준 방향(판을 사진 가운데에 맞추는 데 쓴다). 투척 기구 쪽 보정은 가운데에 맞춘 뒤 따로 돈다(recheck)
                double bearing = (0.5 - cx) * settings.number("camera.hfov_deg");
                out.put("bearingDeg", Math.round(bearing * 10) / 10.0);
                out.put("aimed", Math.abs(bearing) <= settings.number("launch.aim_tolerance_deg"));
                out.put("cut", bbox.get(0).asDouble() < 0.02 || bbox.get(2).asDouble() > 0.98);   // 판이 사진 끝에 잘림
            } else {
                out.put("aimed", false);
            }
        } catch (Exception e) {
            out.put("reason", "재판독 실패: " + message(e));
        }
        return out;
    }

    /** AWAITING_APPROVAL: 정한 간격마다 다시 알린다. */
    private void remind(long id, Map<String, Object> inc) {
        int every = settings.integer("launch.approval_remind_sec");
        if (every <= 0) {
            return;
        }
        Instant last = jdbc.sql("""
                        SELECT max(occurred_at) FROM incident_event
                        WHERE incident_id = ? AND type IN ('APPROVAL_REQUESTED', 'APPROVAL_REMINDER')""")
                .param(id).query(java.sql.Timestamp.class).optional().map(java.sql.Timestamp::toInstant).orElse(Instant.EPOCH);
        if (Duration.between(last, Instant.now()).toSeconds() >= every) {
            event(id, "SYSTEM", "APPROVAL_REMINDER", Map.of(), null);
            jdbc.sql("UPDATE alert SET state = 'OPEN', updated_at = now() WHERE dedup_key = ? AND state <> 'RESOLVED'")
                    .param("incident:" + id).update();
        }
    }

    /** 투척 명령을 보낸다(S2). 쏠 수 없으면 사건을 실패로 돌린다. */
    private void launch(long id, String by, String why) {
        Map<String, Object> inc = row(id);
        long robotId = num(inc.get("responder_id"));
        int seq = jdbc.sql("UPDATE incident SET command_seq = command_seq + 1 WHERE incident_id = ? RETURNING command_seq")
                .param(id).query(Integer.class).single();
        String commandId = "inc-" + id + "-" + seq;
        try {
            robot.post().uri("/internal/robots/{id}/actuate", robotId).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("missionId", num(inc.get("task_id")), "commandId", commandId, "kind", "LAUNCH", "count", Math.max(1, settings.integer("launch.count")),
                            "params", settings.get("launch.params")))
                    .retrieve().toBodilessEntity();
        } catch (Exception e) {
            event(id, "SYSTEM", "LAUNCH_REJECTED", Map.of("commandId", commandId, "reason", message(e)), by);
            fail(id, "투척 명령을 보낼 수 없습니다: " + message(e));
            return;
        }
        state(id, "LAUNCHING");
        event(id, "SYSTEM".equals(by) ? "SYSTEM" : "USER", "LAUNCH_ORDERED", Map.of("commandId", commandId, "reason", why),
                "SYSTEM".equals(by) ? null : by);
    }

    /** LAUNCHING: 로봇이 투척 결과를 알릴 때까지. 쏜 뒤에는 한 번 더 본다. */
    private void awaitLaunch(long id, Map<String, Object> inc) {
        long taskId = num(inc.get("task_id"));
        String commandId = "inc-" + id + "-" + inc.get("command_seq");
        JsonNode done = taskEvent(taskId, "ACTUATED", commandId);
        JsonNode failed = taskEvent(taskId, "ACTUATE_FAILED", commandId);
        if (done != null) {
            state(id, "LAUNCHED");
            event(id, "ROBOT", "LAUNCHED", Map.of("commandId", commandId, "launched", done.path("launched").asInt()), null);
            Map<String, Object> after = look(id, num(inc.get("responder_id")), "after");
            jdbc.sql("UPDATE incident SET after_check = CAST(? AS jsonb), updated_at = now() WHERE incident_id = ?")
                    .params(text(after), id).update();
            event(id, "SYSTEM", "AFTER_CHECKED", after, null);
            if ("NORMAL".equals(after.get("grade"))) {
                close(id, "RESOLVED", "SYSTEM", "투척 후 재판독이 정상");
            } else {
                // 열원이 남아 있다: 로봇은 그 자리에서 계속 감시한다
                state(id, "MONITORING");
                event(id, "SYSTEM", "MONITORING", Map.of("reason", "투척 후에도 열원이 보임 — 현장에 머물며 감시"), null);
                jdbc.sql("UPDATE alert SET detail = ?, updated_at = now() WHERE dedup_key = ? AND state <> 'RESOLVED'")
                        .params("투척함 · 투척 후에도 열원이 보임 — 현장 감시 중", "incident:" + id).update();
            }
        } else if (failed != null) {
            fail(id, "투척 실패: " + failed.path("code").asText() + " " + failed.path("reason").asText());
        } else if (TaskService.TERMINAL.contains(String.valueOf(store.taskStatus(taskId)))) {
            fail(id, "투척 결과를 받기 전에 출동 작업이 끝났습니다");
        }
    }

    /**
     * MONITORING: 투척 뒤에도 열원이 남아 있다. 터틀봇은 그 자리에 머물며 계속 찍어 본다(현장 감시).
     * - 정한 간격마다 다시 판독해 가장 최근 사진과 결과를 남긴다. 등급이 바뀌면 사건 기록에 남긴다.
     * - 연속으로 정상이 나오면 열원이 사라진 것으로 보고 해결로 닫는다.
     * - 그 밖에는 사람이 닫을 때까지 계속한다(다시 쏘려면 수동 투척). 로봇은 풀어 주지 않는다.
     * (젯봇이 붙으면 젯봇은 다른 구역의 순찰을 계속한다 — 이 사건에 묶이는 것은 대응 로봇뿐이다.)
     */
    private void monitor(long id, Map<String, Object> inc) {
        long taskId = num(inc.get("task_id"));
        if (TaskService.TERMINAL.contains(String.valueOf(store.taskStatus(taskId)))) {
            // 로봇이 자리를 떠났다(비상 정지 · 취소 등). 감시를 이어갈 수 없으니 사람이 보게 한다
            state(id, "LAUNCHED");
            event(id, "SYSTEM", "MONITOR_STOPPED", Map.of("reason", "대응 로봇이 자리를 떠나 현장 감시가 끊김"), null);
            jdbc.sql("UPDATE alert SET detail = ?, state = 'OPEN', updated_at = now() WHERE dedup_key = ? AND state <> 'RESOLVED'")
                    .params("현장 감시가 끊김 — 대응 로봇이 자리를 떠남. 확인 필요", "incident:" + id).update();
            return;
        }
        JsonNode prev = json(inc.get("after_check"));
        Instant last = prev.hasNonNull("at") ? Instant.parse(prev.path("at").asText()) : Instant.EPOCH;
        if (Duration.between(last, Instant.now()).toSeconds() < Math.max(3, settings.integer("incident.monitor_interval_sec"))) {
            return;
        }
        Map<String, Object> now = look(id, num(inc.get("responder_id")), "after");
        String grade = String.valueOf(now.get("grade"));
        int streak = "NORMAL".equals(grade) ? prev.path("normalStreak").asInt(0) + 1 : 0;
        now.put("normalStreak", streak);
        now.put("checks", prev.path("checks").asInt(1) + 1);
        jdbc.sql("UPDATE incident SET after_check = CAST(? AS jsonb), updated_at = now() WHERE incident_id = ?")
                .params(text(now), id).update();
        if (!grade.equals(prev.path("grade").asText())) {
            event(id, "SYSTEM", "MONITOR_CHECKED", now, null);
            jdbc.sql("UPDATE alert SET detail = ?, updated_at = now() WHERE dedup_key = ? AND state <> 'RESOLVED'")
                    .params("투척함 · 현장 감시 중 — 지금 " + RuleService.GRADE_KO.getOrDefault(grade, grade), "incident:" + id).update();
        }
        if (streak >= Math.max(1, settings.integer("incident.monitor_clear_count"))) {
            close(id, "RESOLVED", "SYSTEM", "현장 감시 중 열원이 사라짐(연속 " + streak + "회 정상)");
        }
    }

    // ------------------------------------------------------------- 사람이 하는 일(A3)
    public synchronized Map<String, Object> approve(long id, CurrentUser u) {
        Map<String, Object> inc = row(id);
        if (!"AWAITING_APPROVAL".equals(inc.get("state"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "승인 대기 중인 사건이 아닙니다 (" + inc.get("state") + ")");
        }
        if (responseEnded(inc)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "로봇이 이미 자리를 떠났습니다");
        }
        jdbc.sql("UPDATE incident SET approved_by = ?, approved_at = now() WHERE incident_id = ?").params(u.login(), id).update();
        event(id, "USER", "APPROVED", Map.of(), u.login());
        launch(id, u.login(), "사용자 승인");
        return detail(id);
    }

    /** 수동 투척: 로봇이 투척 위치에 서 있으면(도착 · 승인 대기 · 투척함) 모드와 무관하게 쏜다. */
    public synchronized Map<String, Object> manualLaunch(long id, CurrentUser u) {
        Map<String, Object> inc = row(id);
        if (!Set.of("ARRIVED", "AWAITING_APPROVAL", "LAUNCHED", "MONITORING").contains(String.valueOf(inc.get("state")))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "로봇이 투척 위치에 있을 때만 쏠 수 있습니다 (" + inc.get("state") + ")");
        }
        if (TaskService.TERMINAL.contains(String.valueOf(store.taskStatus(num(inc.get("task_id")))))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "로봇이 이미 자리를 떠났습니다");
        }
        launch(id, u.login(), "수동 투척");
        return detail(id);
    }

    public synchronized Map<String, Object> closeByUser(long id, String state, CurrentUser u, String comment) {
        Map<String, Object> inc = row(id);
        if (CLOSED.contains(String.valueOf(inc.get("state")))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "이미 닫힌 사건입니다");
        }
        close(id, state, u.login(), comment == null || comment.isBlank()
                ? ("DISMISSED".equals(state) ? "오탐으로 닫음" : "조치 완료") : comment.trim());
        return detail(id);
    }

    // ------------------------------------------------------------- 닫기 · 실패
    private void close(long id, String state, String by, String reason) {
        Map<String, Object> inc = row(id);
        jdbc.sql("""
                        UPDATE incident SET state = ?, closed_by = ?, closed_at = now(), close_reason = ?, updated_at = now()
                        WHERE incident_id = ?""").params(state, by, reason, id).update();
        event(id, "SYSTEM".equals(by) ? "SYSTEM" : "USER", state, Map.of("reason", reason), "SYSTEM".equals(by) ? null : by);
        alerts.resolveByKey("incident:" + id, by, reason);
        if (inc.get("task_id") != null) {
            finishMission(num(inc.get("task_id")), "COMPLETED", reason);
        }
    }

    /** 실패: 로봇은 풀어 주고, 사건과 경고는 사람이 확인해 닫을 때까지 열어 둔다. */
    private void fail(long id, String reason) {
        Map<String, Object> inc = row(id);
        jdbc.sql("UPDATE incident SET state = 'FAILED', close_reason = ?, updated_at = now() WHERE incident_id = ?")
                .params(reason, id).update();
        event(id, "SYSTEM", "FAILED", Map.of("reason", reason), null);
        jdbc.sql("UPDATE alert SET detail = ?, state = 'OPEN', updated_at = now() WHERE dedup_key = ? AND state <> 'RESOLVED'")
                .params("대응 실패 · " + reason, "incident:" + id).update();
        if (inc.get("task_id") != null) {
            finishMission(num(inc.get("task_id")), "FAILED", reason);
        }
        log.info("사건 #{} 실패: {}", id, reason);
    }

    /** 출동 미션을 끝낸다(로봇의 제어권이 풀리고 밀린 예약이 이어진다). 이미 끝났으면 아무 일도 없다. */
    private void finishMission(long taskId, String result, String reason) {
        String st = store.taskStatus(taskId);
        if (st == null || TaskService.TERMINAL.contains(st)) {
            return;
        }
        try {
            JsonNode res = robot.post().uri("/internal/missions/{id}/finish", taskId).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("result", result, "reason", reason)).retrieve().body(JsonNode.class);
            if (res != null && !res.path("applied").asBoolean()) {
                // 로봇 쪽에 그 미션이 없다(전달 전이거나 이미 끝남): 작업만 정리한다
                robot.post().uri("/internal/missions/{id}/cancel", taskId).contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("reason", reason)).retrieve().toBodilessEntity();
                if (!TaskService.TERMINAL.contains(String.valueOf(store.taskStatus(taskId)))
                        && "UNKNOWN".equals(res.path("state").asText())) {
                    tasks.systemEvent(taskId, "CANCELLED", Map.of("reason", reason));
                    tasks.applyStatus(taskId, "CANCELLED", reason);
                }
            }
        } catch (Exception e) {
            log.info("출동 미션 #{} 종료 전달 실패: {}", taskId, e.toString());
        }
    }

    // ------------------------------------------------------------- 조회
    public List<Map<String, Object>> list(boolean openOnly, int limit) {
        return list(openOnly, limit, null);
    }

    public List<Map<String, Object>> list(boolean openOnly, int limit, String map) {
        String sql = "SELECT * FROM incident WHERE true" + (openOnly ? " AND state NOT IN ('RESOLVED', 'DISMISSED')" : "")
                + (map == null ? "" : " AND map = :map") + " ORDER BY incident_id DESC LIMIT :limit";
        var query = jdbc.sql(sql).param("limit", Math.max(1, Math.min(limit, 200)));
        if (map != null) query = query.param("map", map);
        return query.query().listOfRows()
                .stream().map(this::view).toList();
    }

    public Map<String, Object> detail(long id) {
        Map<String, Object> m = view(row(id));
        List<Map<String, Object>> events = new ArrayList<>();
        for (var e : jdbc.sql("""
                SELECT event_id, source, type, detail::text AS detail, actor, occurred_at FROM incident_event
                WHERE incident_id = ? ORDER BY event_id""").param(id).query().listOfRows()) {
            Map<String, Object> x = new LinkedHashMap<>(e);
            x.put("detail", json(e.get("detail")));
            events.add(x);
        }
        m.put("events", events);
        return m;
    }

    public byte[] image(long id, String kind) {
        String col = switch (kind) {
            case "recheck" -> "recheck_image";
            case "after" -> "after_image";
            default -> "detection_image";
        };
        String p = jdbc.sql("SELECT " + col + " FROM incident WHERE incident_id = ?").param(id).query(String.class)
                .optional().orElse(null);
        if (p == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        try {
            return Files.readAllBytes(Path.of(p));
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    private Map<String, Object> view(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("map", r.get("map"));
        m.put("incidentId", r.get("incident_id"));
        m.put("type", r.get("type"));
        m.put("state", r.get("state"));
        m.put("grade", r.get("grade"));
        m.put("x", r.get("x"));
        m.put("y", r.get("y"));
        m.put("poseQuality", r.get("pose_quality"));
        m.put("detectedBy", r.get("detected_by"));
        m.put("launchMode", r.get("launch_mode"));
        m.put("responderId", r.get("responder_id"));
        m.put("taskId", r.get("task_id"));
        m.put("standoff", json(r.get("standoff")));
        m.put("recheck", json(r.get("recheck")));
        m.put("afterCheck", json(r.get("after_check")));
        m.put("images", Map.of("detection", r.get("detection_image") != null, "recheck", r.get("recheck_image") != null,
                "after", r.get("after_image") != null));
        m.put("approvedBy", r.get("approved_by"));
        m.put("approvedAt", r.get("approved_at"));
        m.put("closedBy", r.get("closed_by"));
        m.put("closedAt", r.get("closed_at"));
        m.put("closeReason", r.get("close_reason"));
        m.put("createdAt", r.get("created_at"));
        m.put("updatedAt", r.get("updated_at"));
        return m;
    }

    // ------------------------------------------------------------- 도우미
    private Map<String, Object> row(long id) {
        return jdbc.sql("SELECT * FROM incident WHERE incident_id = ?").param(id).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "없는 사건"));
    }

    private void state(long id, String state) {
        jdbc.sql("UPDATE incident SET state = ?, updated_at = now() WHERE incident_id = ?").params(state, id).update();
    }

    private void event(long id, String source, String type, Map<String, ?> detail, String actor) {
        jdbc.sql("INSERT INTO incident_event (incident_id, source, type, detail, actor) VALUES (?, ?, ?, CAST(? AS jsonb), ?)")
                .params(id, source, type, text(detail), actor).update();
    }

    private boolean hasEvent(long id, String type) {
        return jdbc.sql("SELECT count(*) FROM incident_event WHERE incident_id = ? AND type = ?").params(id, type)
                .query(Long.class).single() > 0;
    }

    private boolean taskHasEvent(long taskId, String type) {
        return jdbc.sql("SELECT count(*) FROM task_event WHERE task_id = ? AND type = ?").params(taskId, type)
                .query(Long.class).single() > 0;
    }

    /** 출동 작업의 사건 기록에서 그 투척 명령의 결과를 찾는다. 없으면 null. */
    private JsonNode taskEvent(long taskId, String type, String commandId) {
        return jdbc.sql("""
                        SELECT detail::text FROM task_event
                        WHERE task_id = ? AND type = ? AND detail->>'commandId' = ? ORDER BY event_id DESC LIMIT 1""")
                .params(taskId, type, commandId).query(String.class).optional().map(this::json).orElse(null);
    }

    private void saveImage(long id, String kind, byte[] img) {
        try {
            Path f = photoDir.resolve("incident-" + id + "-" + kind + ".jpg");
            Files.write(f, img);
            jdbc.sql("UPDATE incident SET " + (switch (kind) {
                case "recheck" -> "recheck_image";
                case "after" -> "after_image";
                default -> "detection_image";
            }) + " = ? WHERE incident_id = ?").params(f.toString(), id).update();
        } catch (Exception e) {
            log.info("사건 #{} 사진 저장 실패: {}", id, e.toString());
        }
    }

    private String responseEndReason(Map<String, Object> inc, String message) {
        String reason = store.task(num(inc.get("task_id"))).map(t -> (String) t.get("status_reason")).orElse(null);
        return reason == null || reason.isBlank() ? message : message + ": " + reason;
    }

    private boolean responseEnded(Map<String, Object> inc) {
        return TaskService.TERMINAL.contains(String.valueOf(store.taskStatus(num(inc.get("task_id")))));
    }

    private static Long num(Object o) {
        return o == null ? null : ((Number) o).longValue();
    }

    private JsonNode json(Object text) {
        try {
            return text == null ? om.nullNode() : om.readTree(String.valueOf(text));
        } catch (Exception e) {
            return om.nullNode();
        }
    }

    private String text(Object o) {
        try {
            return om.writeValueAsString(o == null ? Map.of() : o);
        } catch (Exception e) {
            return "{}";
        }
    }

    private String message(Exception e) {
        if (e instanceof HttpStatusCodeException h) {
            try {
                return om.readTree(h.getResponseBodyAsString()).path("message").asText(h.getStatusText());
            } catch (Exception ignored) {
                return h.getStatusText();
            }
        }
        return String.valueOf(e.getMessage());
    }
}
