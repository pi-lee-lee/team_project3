package tp3.robot;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tp3.robot.adapter.RobotAdapter;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 투척 명령(INTERFACES.md 2.2 · 4.1). 쏠지 말지는 inspection-service 가 정한다.
 * - 같은 commandId 가 다시 오면 보내지 않고 지난 상태를 돌려준다(actuator_command 표).
 * - 비상 정지나 출동 종료·취소 요청이 있으면 첫 전송과 재전송을 막는다.
 * - 첫 전송에 성공한 명령만 수락 전까지 2초마다 최초 어댑터로 다시 보낸다. 20초 안에 끝나지 않으면 TIMEOUT.
 * - 결과는 그 로봇이 하고 있는 미션의 사건 기록(ACTUATED / ACTUATE_FAILED)으로 보고한다.
 */
@Service
public class ActuatorService {

    private static final Logger log = LoggerFactory.getLogger(ActuatorService.class);
    private static final long TIMEOUT_MS = 20_000;

    // ESTOP은 전송 중단 표시다. FINISHED로 확정하기 전에는 기구의 수락·결과를 받는다.
    private enum Phase { WAITING, ACCEPTED, ESTOP, FINISHED }

    private record Pending(String commandId, long robotId, Long missionId, String kind, int count, String params,
                           RobotAdapter adapter, long startedAt, long stopCount, AtomicBoolean firstAttemptDone,
                           AtomicReference<Phase> phase) {
    }

    private final RobotRepository repo;
    private final RobotRegistry registry;
    private final EstopService estops;
    private final MissionService missions;
    private final ObjectMapper om = new ObjectMapper();
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<Long, AtomicLong> stopCounts = new ConcurrentHashMap<>();
    private final ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "actuator");
        t.setDaemon(true);
        return t;
    });

    public ActuatorService(RobotRepository repo, RobotRegistry registry, MissionService missions, EstopService estops) {
        this.estops = estops;
        this.repo = repo;
        this.registry = registry;
        this.missions = missions;
        registry.setActuatorListener(this::onStatus);
        sched.scheduleWithFixedDelay(this::watch, 2, 2, TimeUnit.SECONDS);
    }

    public Map<String, Object> actuate(long robotId, Long missionId, String commandId, String kind, int count, String params) {
        if (commandId == null || commandId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "commandId 가 필요합니다");
        }
        AtomicLong stops = stopCounts.computeIfAbsent(robotId, ignored -> new AtomicLong());
        long stopCount = stops.get();
        estops.check(robotId);
        if (missionId != null && !missions.isHoldingMission(robotId, missionId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "NOT_READY: 해당 출동 작업이 투척 위치에서 대기 중이 아닙니다");
        }
        var old = repo.actuatorCommand(commandId).orElse(null);
        if (old != null) {
            return Map.of("accepted", true, "duplicate", true, "state", old.get("state"));
        }
        RobotAdapter a = registry.adapter(robotId);
        RobotAdapter.ActuatorState st = a.actuatorState();
        if (st == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "UNSUPPORTED: 투척 기구가 없거나 응답하지 않습니다");
        }
        if (!st.ready()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "NOT_READY: 투척 기구가 준비되지 않았습니다" + (st.fault().isBlank() ? "" : " (" + st.fault() + ")"));
        }
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("kind", kind);
        req.put("count", count);
        req.put("params", params);
        if (!repo.insertActuatorCommand(commandId, robotId, missionId, kind, json(req))) {
            return Map.of("accepted", true, "duplicate", true);
        }
        Pending p = new Pending(commandId, robotId, missionId, kind, count, params, a,
                System.currentTimeMillis(), stopCount, new AtomicBoolean(), new AtomicReference<>(Phase.WAITING));
        pending.put(commandId, p);
        try {
            boolean ended = missionEnded(p);
            // DB 등록 중에는 pending에 없어 정지 표시를 놓칠 수 있다.
            if (stops.get() != stopCount || estops.stopped(robotId)) {
                p.phase().compareAndSet(Phase.WAITING, Phase.ESTOP);
            }
            if (ended && p.phase().compareAndSet(Phase.WAITING, Phase.FINISHED)) {
                throw notSent(p, "NOT_READY", "출동 작업이 종료되거나 취소되어 투척 명령을 보내지 않았습니다.");
            }
            if (p.phase().get() == Phase.WAITING) {
                try {
                    a.actuate(commandId, kind, count, params);
                } catch (RuntimeException e) {
                    // 전송 오류보다 기구 응답이 먼저 확정됐다면 보낸 것으로 처리한다.
                    if (stops.get() != stopCount || estops.stopped(robotId)) {
                        p.phase().compareAndSet(Phase.WAITING, Phase.ESTOP);
                    }
                    if (p.phase().compareAndSet(Phase.WAITING, Phase.FINISHED)) {
                        throw notSent(p, "NOT_READY", "투척 명령의 첫 전송에 실패해 재전송하지 않습니다. 이미 던졌을 수 있으니 현장을 확인하세요.");
                    }
                    if (p.phase().compareAndSet(Phase.ESTOP, Phase.FINISHED)) {
                        throw notSent(p, "ESTOP", "첫 전송 중 비상 정지로 재전송을 멈췄습니다. 이미 던졌을 수 있으니 현장을 확인하세요.");
                    }
                }
            } else if (p.phase().compareAndSet(Phase.ESTOP, Phase.FINISHED)) {
                throw notSent(p, "ESTOP", "비상 정지로 투척 명령을 보내지 않았습니다.");
            }
        } finally {
            p.firstAttemptDone().set(true);
        }
        return Map.of("accepted", true, "duplicate", false, "state", "SENT");
    }

    private ResponseStatusException notSent(Pending p, String code, String reason) {
        finish(p, false, code, reason, 0);
        return new ResponseStatusException(HttpStatus.CONFLICT, code + ": " + reason);
    }

    /** 정지 요청에서는 메모리만 갱신한다. 정지 뒤 새로 들어온 명령은 건드리지 않는다. */
    public void stopRetries(long robotId) {
        AtomicLong stops = stopCounts.get(robotId);
        if (stops == null) return;   // 아직 이 로봇에 들어온 명령이 없다.
        long count = stops.incrementAndGet();
        for (Pending p : pending.values()) {
            if (p.robotId() == robotId && p.stopCount() < count) {
                p.phase().compareAndSet(Phase.WAITING, Phase.ESTOP);
            }
        }
    }

    private void onStatus(long robotId, RobotAdapter.ActuatorStatus s) {
        Pending p = pending.get(s.commandId());
        if (p == null || p.robotId() != robotId) {
            return;   // 모르는 명령이거나 이미 끝난 명령의 재전송
        }
        // 정지 표시 뒤에 수락이 확인돼도 재전송은 하지 않고 결과만 기다린다.
        if ("ACCEPTED".equals(s.state())) {
            if (p.phase().compareAndSet(Phase.WAITING, Phase.ACCEPTED)
                    || p.phase().compareAndSet(Phase.ESTOP, Phase.ACCEPTED)) {
                repo.actuatorState(s.commandId(), "ACCEPTED", null);
            }
            return;
        }
        if ("DONE".equals(s.state()) || "FAILED".equals(s.state())) {
            // 수락 응답을 놓쳐도 watch가 실패를 확정하기 전이면 기구 결과를 따른다.
            if (p.phase().getAndSet(Phase.FINISHED) != Phase.FINISHED) {
                finish(p, "DONE".equals(s.state()), s.code(), s.reason(), s.launched());
            }
        }
    }

    private boolean missionEnded(Pending p) {
        return p.missionId() != null && !missions.isHoldingMission(p.robotId(), p.missionId());
    }

    private void watch() {
        long now = System.currentTimeMillis();
        for (Pending p : pending.values()) {
            try {
                // 첫 전송과 미전송 실패 처리는 actuate가 맡는다.
                if (!p.firstAttemptDone().get()) continue;
                if (estops.stopped(p.robotId())) p.phase().compareAndSet(Phase.WAITING, Phase.ESTOP);
                Phase phase = p.phase().get();
                if (phase == Phase.FINISHED) continue;
                if (phase == Phase.ESTOP) {
                    failIfUnchanged(p, Phase.ESTOP, "ESTOP",
                            "비상 정지로 재전송을 멈췄습니다. 이미 던졌을 수 있으니 현장을 확인하세요.");
                } else if (now - p.startedAt() > TIMEOUT_MS) {
                    failIfUnchanged(p, phase, "TIMEOUT", "투척 기구가 시간 안에 응답하지 않았습니다");
                } else if (phase == Phase.WAITING) {
                    if (missionEnded(p)) {
                        failIfUnchanged(p, Phase.WAITING, "NOT_READY",
                                "출동 작업이 종료되거나 취소되어 재전송을 멈췄습니다. 이미 던졌을 수 있으니 현장을 확인하세요.");
                        continue;
                    }
                    // 같은 로봇 ID라도 설정을 다시 저장하면 다른 기구에 연결될 수 있다.
                    if (registry.adapterOrNull(p.robotId()) != p.adapter()) {
                        failIfUnchanged(p, Phase.WAITING, "NOT_READY",
                                "로봇 연결 설정이 바뀌어 재전송을 멈췄습니다. 이미 던졌을 수 있으니 현장을 확인하세요.");
                    } else if (!estops.stopped(p.robotId()) && p.phase().get() == Phase.WAITING) {
                        p.adapter().actuate(p.commandId(), p.kind(), p.count(), p.params());
                    }
                }
            } catch (Exception e) {
                log.debug("actuator watch {}: {}", p.commandId(), e.toString());
            }
        }
    }

    // 검사 도중 수락이나 정지가 먼저 처리됐다면 이전 상태에 근거한 실패를 기록하지 않는다.
    private void failIfUnchanged(Pending p, Phase expected, String code, String reason) {
        if (p.phase().compareAndSet(expected, Phase.FINISHED)) {
            finish(p, false, code, reason, 0);
        }
    }

    private void finish(Pending p, boolean ok, String code, String reason, int launched) {
        if (!pending.remove(p.commandId(), p)) {
            return;
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("commandId", p.commandId());
        d.put("launched", launched);
        d.put("code", code == null ? "" : code);
        d.put("reason", reason == null ? "" : reason);
        if (!repo.actuatorState(p.commandId(), ok ? "DONE" : "FAILED", json(d))) {
            return;
        }
        if (p.missionId() != null) {
            missions.report(p.missionId(), ok ? "ACTUATED" : "ACTUATE_FAILED", d);
        }
        log.info("투척 명령 {} → {} {}", p.commandId(), ok ? "DONE" : "FAILED", code);
    }

    private String json(Object o) {
        try {
            return om.writeValueAsString(o);
        } catch (Exception e) {
            return "{}";
        }
    }
}
