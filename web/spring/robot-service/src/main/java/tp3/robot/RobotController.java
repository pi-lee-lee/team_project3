package tp3.robot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tp3.common.CurrentUser;
import tp3.robot.adapter.RobotAdapter;

import java.io.InputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
public class RobotController {

    private static final Logger log = LoggerFactory.getLogger(RobotController.class);
    private static final Set<String> LAUNCHERS = Set.of("mock", "arduino");
    private final RobotRepository repo;
    private final RobotRegistry registry;
    private final EstopService estops;
    private final ControlService control;
    private final MissionService missions;
    private final ActuatorService actuators;
    private final KeepoutService keepout;
    private final ObjectMapper om = new ObjectMapper();

    public RobotController(RobotRepository repo, RobotRegistry registry, ControlService control, MissionService missions,
                           KeepoutService keepout, ActuatorService actuators, EstopService estops) {
        this.estops = estops;
        this.actuators = actuators;
        this.keepout = keepout;
        this.repo = repo;
        this.registry = registry;
        this.control = control;
        this.missions = missions;
    }

    // ------------------------------------------------------------- 사용자 (역할 1·2·3, ADMIN)
    @GetMapping("/api/robots")
    public List<Map<String, Object>> list() {
        return repo.robots().stream().map(r -> summary(r, false)).toList();
    }

    @GetMapping("/api/robots/{id}/status")
    public Map<String, Object> status(@PathVariable long id) {
        var r = repo.robot(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        Map<String, Object> m = summary(r, false);
        RobotAdapter a = registry.adapterOrNull(id);
        if (a != null) {
            var s = a.state();
            m.put("navReady", s.navReady());
            m.put("localized", s.localized());
            m.put("pose", s.pose());
            m.put("batteryPercent", s.batteryPercent());
            m.put("frontObstacleM", s.frontObstacleM());
            m.put("ageMs", s.ageMs());
            m.put("capabilities", a.capabilities());
            m.put("mapPose", a.mapView().pose());
            var ls = a.actuatorState();
            m.put("launcher", ls == null ? null : Map.of("ready", ls.ready(), "remaining", ls.remaining() == null ? -1 : ls.remaining(), "fault", ls.fault()));
        }
        return m;
    }

    @GetMapping("/api/robots/{id}/snapshot")
    public ResponseEntity<byte[]> snapshot(@PathVariable long id) throws Exception {
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(registry.adapter(id).snapshot());
    }

    /** MJPEG 영상 중계. 브라우저는 <img src> 로 연결한다. */
    @GetMapping("/api/robots/{id}/stream")
    public ResponseEntity<StreamingResponseBody> stream(@PathVariable long id) throws Exception {
        RobotAdapter.MjpegStream s = registry.adapter(id).openStream();
        StreamingResponseBody body = out -> {
            try (InputStream in = s.body()) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            }
        };
        return ResponseEntity.ok().header("Content-Type", s.contentType()).header("Cache-Control", "no-store")
                .body(body);
    }

    // ------------------------------------------------------------- 지도 모드
    /** 지도 정보. 지도가 아직 없으면 404. */
    @GetMapping("/api/robots/{id}/map")
    public RobotAdapter.MapInfo mapInfo(@PathVariable long id) {
        RobotAdapter.MapInfo info = registry.adapter(id).mapInfo();
        if (info == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "지도를 아직 받지 못했습니다");
        }
        return info;
    }

    @GetMapping("/api/robots/{id}/map.png")
    public ResponseEntity<byte[]> mapPng(@PathVariable long id) {
        byte[] png = registry.adapter(id).mapPng();
        if (png == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).header("Cache-Control", "no-cache").body(png);
    }

    /** 지도 위 실시간 표시: 로봇 위치(지도 좌표), 라이다 점, 계획 경로, 제어기 방향(control), 지도 이동 목적지 상태. */
    @GetMapping("/api/robots/{id}/mapview")
    public Map<String, Object> mapView(@PathVariable long id) {
        RobotAdapter.MapView v = registry.adapter(id).mapView();
        Map<String, Object> m = new HashMap<>();
        m.put("pose", v.pose());
        m.put("scan", v.scan());
        m.put("path", v.path());
        m.put("control", v.control());
        m.put("manualGoal", missions.manualGoal(id));
        m.put("mission", missions.active(id));
        return m;
    }

    /** body: {"x":1.0,"y":2.0,"yaw":0.0} (지도 좌표, rad). 제어권을 가진 사용자만. */
    @PostMapping("/api/robots/{id}/goto")
    public Map<String, Object> goTo(@PathVariable long id, @RequestBody JsonNode b, HttpServletRequest req) {
        if (!b.path("x").isNumber() || !b.path("y").isNumber() || (b.has("yaw") && !b.path("yaw").isNumber())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "목표 좌표가 올바르지 않습니다");
        }
        return missions.goTo(id, CurrentUser.from(req).id(), b.path("x").asDouble(), b.path("y").asDouble(),
                b.path("yaw").asDouble(0));
    }

    /** body: {"x":1.0,"y":2.0,"yaw":0.0} (지도 좌표, rad). 위치 추정 초기 위치(rviz 2D Pose Estimate 대신). 제어권을 가진 사용자만. */
    @PostMapping("/api/robots/{id}/initialpose")
    public Map<String, Object> initialPose(@PathVariable long id, @RequestBody JsonNode b, HttpServletRequest req) {
        if (!b.path("x").isNumber() || !b.path("y").isNumber() || !b.path("yaw").isNumber()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "초기 위치가 올바르지 않습니다");
        }
        return missions.setInitialPose(id, CurrentUser.from(req).id(), b.path("x").asDouble(), b.path("y").asDouble(),
                b.path("yaw").asDouble());
    }

    // ------------------------------------------------------------- 금지구역 (조회는 모두, 설정 · 삭제는 ADMIN · 1 관리자 — 게이트웨이 규칙)
    @GetMapping("/api/robots/{id}/zones")
    public List<Map<String, Object>> zones(@PathVariable long id) {
        return keepout.list(id);
    }

    /** body: {"name":"공사 중","x1":1.0,"y1":2.0,"x2":2.0,"y2":3.0} (지도 좌표: 끌기 시작한 점과 놓은 점) */
    @PostMapping("/api/robots/{id}/zones")
    public List<Map<String, Object>> addZone(@PathVariable long id, @RequestBody JsonNode b, HttpServletRequest req) {
        for (String k : List.of("x1", "y1", "x2", "y2")) {
            if (!b.path(k).isNumber()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, k + " 가 필요합니다");
            }
        }
        return keepout.create(id, b.path("name").asText(""), b.path("x1").asDouble(), b.path("y1").asDouble(),
                b.path("x2").asDouble(), b.path("y2").asDouble(), CurrentUser.from(req).login());
    }

    @DeleteMapping("/api/robots/{id}/zones/{zoneId}")
    public List<Map<String, Object>> deleteZone(@PathVariable long id, @PathVariable long zoneId) {
        return keepout.delete(id, zoneId);
    }

    @PostMapping("/api/robots/{id}/goto/cancel")
    public Map<String, Object> cancelGoTo(@PathVariable long id) {
        missions.cancelManual(id);
        return Map.of("cancelled", true);
    }

    @PostMapping("/api/robots/{id}/control/acquire")
    public Map<String, Object> acquire(@PathVariable long id, HttpServletRequest req) {
        return control.acquire(id, CurrentUser.from(req)).view();
    }

    @PostMapping("/api/robots/{id}/control/release")
    public Map<String, Object> release(@PathVariable long id, HttpServletRequest req) {
        missions.cancelManual(id);
        control.release(id, CurrentUser.from(req));
        return Map.of("released", true);
    }

    /** 비상 정지는 모든 로그인 사용자가 쓸 수 있다. */
    @PostMapping({"/api/robots/{id}/estop", "/api/admin/robots/{id}/estop"})
    public Map<String, Object> estop(@PathVariable long id, HttpServletRequest req) {
        String by = CurrentUser.from(req).login();
        var stop = estops.mark(id, by);
        RuntimeException retryFailure = null;
        try {
            actuators.stopRetries(id);
        } catch (RuntimeException e) {
            retryFailure = e;
        }
        try {
            return missions.emergencyStop(id, stop);
        } finally {
            estops.complete(id, stop);
            // 중단 실패 로그도 주행 정지 시도 뒤에 남긴다.
            if (retryFailure != null) log.error("로봇 {} 재전송 중단 실패", id, retryFailure);
        }
    }

    @PostMapping("/api/robots/{id}/estop/release")
    public Map<String, Object> releaseEstop(@PathVariable long id) {
        estops.release(id);
        return Map.of("stopped", false);
    }

    // ------------------------------------------------------------- 관리자
    @GetMapping("/api/admin/robots")
    public List<Map<String, Object>> adminList() {
        return repo.robots().stream().map(r -> summary(r, true)).toList();
    }

    @PostMapping("/api/admin/robots")
    public Map<String, Object> create(@RequestBody JsonNode body) throws Exception {
        String type = validType(body.path("adapterType").asText());
        String code = body.path("code").asText();
        if (code.isBlank() || body.path("name").asText().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "코드와 이름이 필요합니다");
        }
        long id = repo.insertRobot(code, body.path("name").asText(), type, configText(body),
                body.path("enabled").asBoolean(true));
        var r = repo.robot(id).orElseThrow();
        registry.load(r);
        return summary(r, true);
    }

    /** 연결 설정 변경 = 시뮬레이션 → 실제 로봇 교체 지점. 저장하면 어댑터를 다시 만든다. */
    @PutMapping("/api/admin/robots/{id}")
    public Map<String, Object> update(@PathVariable long id, @RequestBody JsonNode body) throws Exception {
        var cur = repo.robot(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (missions.active(id) != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "점검 작업 중에는 설정을 바꿀 수 없습니다");
        }
        repo.updateRobot(id, body.path("name").asText(cur.name()),
                validType(body.path("adapterType").asText(cur.adapterType())),
                body.has("config") ? configText(body) : cur.config(), body.path("enabled").asBoolean(cur.enabled()));
        control.clear(id);
        var r = repo.robot(id).orElseThrow();
        registry.load(r);
        return summary(r, true);
    }

    @PostMapping("/api/admin/robots/{id}/revoke-control")
    public Map<String, Object> revoke(@PathVariable long id) {
        missions.cancelManual(id);
        var prev = control.revoke(id);
        return Map.of("revoked", prev != null && "USER".equals(prev.kind()),
                "from", prev == null ? "" : prev.login());
    }

    private String configText(JsonNode body) throws Exception {
        JsonNode c = body.path("config");
        if (c.isTextual()) {
            c = om.readTree(c.asText());
        }
        if (!c.isObject()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "config 는 JSON 객체여야 합니다");
        }
        if (c.has("map") && (!c.path("map").isTextual() || c.path("map").asText().length() > 64
                || !c.path("map").asText().equals(c.path("map").asText().strip())))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "지도 이름은 양쪽 공백 없이 64자 이내로 입력하세요");
        if (c.has("physical") && !c.path("physical").isBoolean())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "실물 여부는 참 또는 거짓이어야 합니다");
        if (c.has("launcher") && !LAUNCHERS.contains(c.path("launcher").asText()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "launcher는 \"arduino\"(실물 기구) 또는 \"mock\"(모의)만 지정할 수 있습니다");
        return c.toString();
    }

    private static String validType(String t) {
        if (!Set.of("ROSBRIDGE", "MOCK").contains(t)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "adapterType 은 ROSBRIDGE 또는 MOCK");
        }
        return t;
    }

    Map<String, Object> summary(RobotRepository.Robot r, boolean withConfig) {
        Map<String, Object> m = new HashMap<>();
        m.put("robotId", r.robotId());
        m.put("code", r.code());
        m.put("name", r.name());
        m.put("adapterType", r.adapterType());
        m.put("enabled", r.enabled());
        m.put("estop", estops.info(r.robotId()));
        RobotAdapter a = registry.adapterOrNull(r.robotId());
        m.put("connected", a != null && a.state().connected());
        m.put("hasLauncher", a == null ? null : a.hasLauncher());
        var lease = control.holder(r.robotId());
        m.put("control", lease == null ? null : lease.view());
        m.put("mission", missions.active(r.robotId()));
        try {
            JsonNode cfg = om.readTree(r.config());
            m.put("map", cfg.path("map").textValue());
            m.put("physical", cfg.path("physical").asBoolean(false));
            boolean configured = LAUNCHERS.contains(cfg.path("launcher").asText());
            // 기구 설정이 없는 실물은 어댑터가 없어도 비상 정지 해제를 기다릴 대상이 아니다.
            if (!configured && cfg.path("physical").booleanValue()) {
                m.put("hasLauncher", false);
            } else if (a != null && "MOCK".equals(r.adapterType()) && configured) {
                m.put("hasLauncher", true);
            }
            if (withConfig) m.put("config", cfg);
        } catch (Exception e) {
            m.put("map", null);
            m.put("physical", false);
            if (withConfig) m.put("config", r.config());
        }
        return m;
    }
}
