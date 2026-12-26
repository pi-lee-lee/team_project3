package tp3.robot;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 내부망 전용: inspection-service 와 gateway 가 호출한다. */
@RestController
@RequestMapping("/internal")
public class InternalController {

    private final MissionService missions;
    private final RobotController robots;
    private final RobotRepository repo;
    private final RobotRegistry registry;
    private final ActuatorService actuators;
    private final SimService sim;

    public InternalController(MissionService missions, RobotController robots, RobotRepository repo,
                              RobotRegistry registry, ActuatorService actuators, SimService sim) {
        this.actuators = actuators;
        this.sim = sim;
        this.missions = missions;
        this.robots = robots;
        this.repo = repo;
        this.registry = registry;
    }

    /** body: {"missionId": 12, "robotId": 1, "waypoints": [{"pointId":1,"code":"P1","x":1.0,"y":0.0,"yaw":0.0}]} */
    @PostMapping("/missions")
    public Map<String, Object> submit(@RequestBody JsonNode body) {
        return missions.submit(body.path("missionId").asLong(), body.path("robotId").asLong(),
                body.path("map").textValue(), body.path("kind").asText("INSPECTION"), MissionService.parseWaypoints(body.path("waypoints")));
    }

    @PostMapping("/missions/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable long id, @RequestBody(required = false) Map<String, String> body) {
        return missions.cancel(id, body == null ? "사용자 취소" : body.getOrDefault("reason", "사용자 취소"));
    }

    /** HOLDING 중인 출동 미션을 끝낸다. body: {"result": "COMPLETED"|"FAILED", "reason": "..."} */
    @PostMapping("/missions/{id}/finish")
    public Map<String, Object> finish(@PathVariable long id, @RequestBody JsonNode body) {
        return missions.finish(id, body.path("result").asText("COMPLETED"), body.path("reason").asText(""));
    }

    /**
     * 시뮬레이션 전용: 시뮬레이션 도구를 실행하고 끝날 때까지 기다린다. body: {"tool": "fire"|"target", "args": [...]}
     * → {"ok", "code", "output"}
     */
    @PostMapping("/robots/{id}/sim")
    public Map<String, Object> simCommand(@PathVariable long id, @RequestBody JsonNode body) {
        java.util.List<String> args = new java.util.ArrayList<>();
        body.path("args").forEach(a -> args.add(a.asText()));
        return sim.run(id, body.path("tool").asText(), args);
    }

    /** 조준 보정: 대기 중인 출동 로봇을 제자리에서 돌린다. body: {"deltaDeg": 9.6} (+ = 왼쪽으로) */
    @PostMapping("/missions/{id}/aim")
    public Map<String, Object> aim(@PathVariable long id, @RequestBody JsonNode body) {
        return missions.aim(id, Math.toRadians(body.path("deltaDeg").asDouble()));
    }

    /** 거리 맞추기: 투척 위치에서 대기 중인 출동 로봇을 정면으로 곧게 움직인다. body: {"deltaM": 0.05} (+ = 앞으로) */
    @PostMapping("/missions/{id}/advance")
    public Map<String, Object> advance(@PathVariable long id, @RequestBody JsonNode body) {
        return missions.advance(id, body.path("deltaM").asDouble());
    }

    /** 화재 위치 재기: 미션이 없는 로봇을 제자리에서 돌린다. body: {"deltaDeg": 9.6} (+ = 왼쪽으로) */
    @PostMapping("/robots/{id}/turn")
    public Map<String, Object> turn(@PathVariable long id, @RequestBody JsonNode body) {
        return missions.turnIdle(id, Math.toRadians(body.path("deltaDeg").asDouble()));
    }

    /** 로봇 정면 기준 angleDeg 방향(+ = 왼쪽)의 라이다 거리(±1.5° 중앙값). → {"rangeM": 1.72 또는 null} */
    @GetMapping("/robots/{id}/range")
    public Map<String, Object> range(@PathVariable long id, @RequestParam(defaultValue = "0") double angleDeg) {
        Map<String, Object> out = new HashMap<>();
        out.put("rangeM", registry.adapter(id).rangeAt(Math.toRadians(angleDeg), Math.toRadians(1.5)));
        return out;
    }

    /** 투척 명령. body: {"missionId", "commandId", "kind": "LAUNCH", "count": 1, "params": {}} — 결과는 미션의 사건 기록으로 간다. */
    @PostMapping("/robots/{id}/actuate")
    public Map<String, Object> actuate(@PathVariable long id, @RequestBody JsonNode body) {
        JsonNode missionId = body.path("missionId");
        if (!missionId.isIntegralNumber() || !missionId.canConvertToLong()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "출동 작업 번호(missionId)가 필요합니다");
        }
        return actuators.actuate(id, missionId.longValue(), body.path("commandId").asText(), body.path("kind").asText("LAUNCH"),
                Math.max(1, body.path("count").asInt(1)), body.path("params").isObject() ? body.path("params").toString() : "{}");
    }

    /** 지금 사진 + 그 순간의 지도 위 위치(헤더 X-Pose: "x,y,yaw"). 위치를 모르면 헤더가 없다. */
    @GetMapping("/robots/{id}/snapshot")
    public org.springframework.http.ResponseEntity<byte[]> snapshot(@PathVariable long id) throws Exception {
        var bound = registry.mappedAdapter(id);
        var a = bound.adapter();
        var pose = a.mapView().pose();
        byte[] img = a.snapshot();
        var b = org.springframework.http.ResponseEntity.ok().contentType(org.springframework.http.MediaType.IMAGE_JPEG);
        if (bound.map() != null)
            b.header("X-Map", java.net.URLEncoder.encode(bound.map(), java.nio.charset.StandardCharsets.UTF_8));
        if (pose != null) {
            b.header("X-Pose", pose.x() + "," + pose.y() + "," + pose.yaw());
        }
        return b.body(img);
    }

    /** 투척 위치 후보. body: {"targetX", "targetY", "rangeM", "toleranceM", "max"} */
    @PostMapping("/robots/{id}/standoff")
    public Map<String, Object> standoff(@PathVariable long id, @RequestBody JsonNode b) {
        var a = registry.adapterOnMap(id, b.path("map").textValue());
        var grid = a.grid();
        if (grid == null) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                    "지도를 아직 받지 못했습니다");
        }
        return Map.of("candidates", Standoff.candidates(grid, a.mapView().pose(), b.path("targetX").asDouble(),
                b.path("targetY").asDouble(), b.path("rangeM").asDouble(1.0), b.path("toleranceM").asDouble(0.2),
                Math.max(1, b.path("max").asInt(8))));
    }

    /**
     * 지도 위 한 점에서 한 방향으로 처음 만나는 벽 · 설비의 자리. body: {"x", "y", "angleRad", "maxM"}
     * → {"hit": {"x", "y", "distanceM"} 또는 null}. 순찰 감시(inspection-service PatrolWatchService)가 쓴다.
     */
    @PostMapping("/robots/{id}/raycast")
    public Map<String, Object> raycast(@PathVariable long id, @RequestBody JsonNode b) {
        var grid = registry.adapterOnMap(id, b.path("map").textValue()).grid();
        if (grid == null) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                    "지도를 아직 받지 못했습니다");
        }
        Map<String, Object> out = new HashMap<>();
        out.put("hit", Standoff.ray(grid, b.path("x").asDouble(), b.path("y").asDouble(), b.path("angleRad").asDouble(),
                b.path("maxM").asDouble(6.0)));
        return out;
    }

    @GetMapping("/robots/{id}")
    public Map<String, Object> robot(@PathVariable long id) {
        return robots.status(id);
    }

    /** 로봇 목록(연결 · 임무 상태 포함). 화재 출동에 보낼 로봇을 고를 때 쓴다. */
    @GetMapping("/robots")
    public List<Map<String, Object>> list() {
        return robots.list();
    }

    /** A6 시스템 상태용: 로봇별 연결·갱신 상태와 미전송 보고 수. */
    @GetMapping("/robots/status")
    public List<Map<String, Object>> status() {
        var stats = repo.outboxStats();
        return repo.robots().stream().map(r -> {
            Map<String, Object> m = new HashMap<>();
            m.put("code", r.code());
            m.put("enabled", r.enabled());
            var a = registry.adapterOrNull(r.robotId());
            m.put("connected", a != null && a.state().connected());
            m.put("ageMs", a == null ? Map.of() : a.state().ageMs());
            m.put("outboxPending", stats.get("pending"));
            return m;
        }).toList();
    }
}
