package tp3.robot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tp3.robot.adapter.RobotAdapter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 미션 실행: 출발 전 검사 → 지점마다 (이동 → 도착 → 촬영) → 완료.
 * 각 단계의 사실은 report_outbox 에 먼저 저장하고 OutboxSender 가 inspection-service 로 보낸다.
 * 같은 mission_id 로 다시 요청하면 새로 실행하지 않고 현재 상태를 돌려준다(중복 명령 처리).
 */
@Service
public class MissionService {

    private static final Logger log = LoggerFactory.getLogger(MissionService.class);
    private static final long GOAL_TIMEOUT_MS = 300_000;
    // Waffle Pi 회전 반경 약 0.24m(Standoff.ROBOT_RADIUS) + 여유 0.06m + 바퀴 축 뒤 라이다 오프셋 약 0.064m.
    private static final double TURN_CLEARANCE_M = 0.36;

    /** action: CAPTURE(도착해 촬영, 기본) / HOLD(출동: 도착만 알리고 기다린다)
     *  exitZone: 비상구 점검 지점의 비상구 앞 구역 [x1, y1, x2, y2](없으면 null). 로봇이 이 안에서 막히면 복구 없이 바로 진입 불가. */
    public record Waypoint(long pointId, String code, double x, double y, double yaw, String action, double[] exitZone) {
        public Waypoint(long pointId, String code, double x, double y, double yaw, String action) {
            this(pointId, code, x, y, yaw, action, null);
        }
    }

    private static final class Running {
        final long missionId;
        final long robotId;
        volatile boolean cancelRequested;
        volatile String cancelReason;
        volatile String currentGoal;
        volatile Long currentPoint;
        volatile boolean holding;
        /** 출동 미션을 끝내라는 신호: [결과(COMPLETED/FAILED), 사유] */
        final CompletableFuture<String[]> finish = new CompletableFuture<>();
        final Map<String, CompletableFuture<RobotAdapter.GoalStatus>> waits = new ConcurrentHashMap<>();
        final Map<String, Boolean> activeSeen = new ConcurrentHashMap<>();

        Running(long missionId, long robotId) {
            this.missionId = missionId;
            this.robotId = robotId;
        }
    }

    private final RobotRepository repo;
    private final RobotRegistry registry;
    private final EstopService estops;
    private final ControlService control;
    private final ObjectMapper om = new ObjectMapper();
    private final Map<Long, Running> runningByRobot = new ConcurrentHashMap<>();
    private final Map<Long, AtomicLong> stopCounts = new ConcurrentHashMap<>();
    /** 관제 화면 지도 모드에서 사용자가 찍은 목적지(점검 작업과 별개). 로봇별 최근 상태. */
    private final Map<Long, Map<String, Object>> manualGoals = new ConcurrentHashMap<>();

    // ------------------------------------------------------------- 같은 지도의 경로 예약
    // 목표를 보낼 때 (현재 위치 → 목적지) 직선을 예약한다. 새 목표의 직선이 같은 지도에 있는 다른 로봇의 예약 직선이나
    // 그 로봇이 지금 따라가는 계획 경로(/plan)와 RESERVE_GAP_M 안으로 겹치면 나중 목표를 보류(HELD)하고, 겹침이 풀리거나
    // HOLD_MAX_MS 가 지나면 보낸다(그때부터는 로봇끼리 서로 몸체 · 경로를 보고 비킨다).
    record Reservation(String map, double fx, double fy, double tx, double ty) {}

    private final Map<Long, Reservation> reservations = new ConcurrentHashMap<>();
    static final double RESERVE_GAP_M = 0.6;
    static final long HOLD_MAX_MS = 60_000;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    public MissionService(RobotRepository repo, RobotRegistry registry, ControlService control, EstopService estops) {
        this.estops = estops;
        this.repo = repo;
        this.registry = registry;
        this.control = control;
        registry.setGoalListener(this::onGoalStatus);
    }

    /** 서비스가 재시작되면 실행 중이던 미션의 실제 결과를 알 수 없다. 그 사실을 기록한다. */
    @EventListener(ApplicationReadyEvent.class)
    @Order(2)
    public void recover() {
        for (var m : repo.unfinishedMissions()) {
            repo.missionState(m.missionId(), "INTERRUPTED", "robot-service restarted");
            event(m.missionId(), "MISSION_INTERRUPTED",
                    Map.of("reason", "로봇 서비스가 재시작되어 실행 결과를 알 수 없습니다. 로봇 상태를 확인하세요"));
            try {
                var a = registry.adapterOrNull(m.robotId());
                if (a != null && !estops.stopped(m.robotId())) {
                    a.stop();
                }
            } catch (Exception ignored) {
                // 연결 전이면 로봇 측 워치독에 맡긴다
            }
        }
    }

    // ------------------------------------------------------------- 요청
    public synchronized Map<String, Object> submit(long missionId, long robotId, String map, String kind, List<Waypoint> waypoints) {
        AtomicLong stops = stopCounts.computeIfAbsent(robotId, id -> new AtomicLong());
        long before = stops.get();
        estops.check(robotId);
        boolean response = "RESPONSE".equals(kind);
        var existing = repo.mission(missionId);
        if (existing.isPresent()) {
            return Map.of("missionId", missionId, "state", existing.get().state(), "duplicate", true);
        }
        repo.robot(robotId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "로봇이 없습니다"));
        RobotAdapter adapter = registry.adapterOnMap(robotId, map);
        if (runningByRobot.containsKey(robotId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "로봇이 다른 점검 작업을 수행 중입니다");
        }
        if (!adapter.state().connected()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "로봇과 연결되어 있지 않습니다");
        }
        if (response) {
            cancelManual(robotId);
            control.revoke(robotId);      // 화재 출동은 사용자 조종보다 먼저다
        }
        if (!control.takeForMission(robotId)) {
            var h = control.holder(robotId);
            throw new ResponseStatusException(HttpStatus.CONFLICT, (h == null ? "다른 사용자" : h.login()) + " 님이 조종 중입니다");
        }
        try {
            repo.insertMission(missionId, robotId, om.writeValueAsString(waypoints), response ? "RESPONSE" : "INSPECTION");
        } catch (Exception e) {
            control.releaseMission(robotId);
            throw new IllegalStateException(e);
        }
        Running run = new Running(missionId, robotId);
        runningByRobot.put(robotId, run);
        // DB 등록 중에는 진행 목록에 없어 비상 정지 표시를 놓칠 수 있다.
        if ((stops.get() != before || estops.stopped(robotId)) && !run.cancelRequested) markCancelled(run, "등록 중 비상 정지");
        event(missionId, "ACCEPTED", Map.of("robotId", robotId, "points", waypoints.size()));
        if (response) {
            pool.submit(() -> executeResponse(run, adapter, waypoints));
        } else {
            pool.submit(() -> execute(run, adapter, waypoints));
        }
        return Map.of("missionId", missionId, "state", "ACCEPTED", "duplicate", false);
    }

    public synchronized Map<String, Object> cancel(long missionId, String reason) {
        var m = repo.mission(missionId).orElse(null);
        if (m == null) {
            return Map.of("applied", false, "state", "UNKNOWN");
        }
        Running run = runningByRobot.get(m.robotId());
        if (run == null || run.missionId != missionId) {
            return Map.of("applied", false, "state", m.state());
        }
        markCancelled(run, reason);
        String g = run.currentGoal;
        try {
            registry.adapter(m.robotId()).cancelGoal(g == null ? "*" : g);
        } catch (Exception e) {
            log.warn("cancel send failed: {}", e.toString());
        }
        completeCancellation(run, reason);
        return Map.of("applied", true, "state", "CANCELLING");
    }

    private static void markCancelled(Running run, String reason) {
        run.cancelReason = reason;
        run.cancelRequested = true;
    }

    private static void completeCancellation(Running run, String reason) {
        try {
            run.waits.forEach((id, f) -> f.complete(new RobotAdapter.GoalStatus(id, "CANCELED", reason)));
        } finally {
            run.finish.complete(new String[]{"CANCELLED", reason});
        }
    }

    /** 비상 정지: 메모리에 취소를 표시하고 DB 조회나 미션 잠금 없이 정지부터 보낸다. */
    public Map<String, Object> emergencyStop(long robotId, EstopService.Stop stop) {
        String by = stop.info.by();
        AtomicLong stops = stopCounts.get(robotId);
        if (stops != null) stops.incrementAndGet();
        Running run = runningByRobot.get(robotId);
        String reason = "비상 정지 (" + by + ")";
        if (run != null) markCancelled(run, reason);
        RuntimeException manualFailure = null;
        try {
            markManualCancelled(robotId, reason);
        } catch (RuntimeException e) {
            manualFailure = e;   // 로그도 정지 전송 뒤에 남긴다.
        }

        RuntimeException stopFailure = null;
        try {
            registry.adapter(robotId).stop();
            stop.attempted(true);
        } catch (RuntimeException e) {
            stop.attempted(false);  // 뒤의 DB 기록이 지연돼도 정지 재전송을 시작한다.
            stopFailure = e;
        }
        if (manualFailure != null) log.warn("로봇 {} 지도 이동 취소 표시 실패", robotId, manualFailure);
        if (run != null) {
            try {
                completeCancellation(run, reason);
            } catch (RuntimeException e) {
                log.warn("미션 {} 비상 정지 후 대기 해제 실패", run.missionId, e);
            }
        }
        try {
            control.revoke(robotId);
        } catch (RuntimeException e) {
            log.warn("로봇 {} 비상 정지 후 제어권 회수 실패", robotId, e);
        }
        if (run != null) {
            try {
                event(run.missionId, "EMERGENCY_STOP", Map.of("by", by));
            } catch (RuntimeException e) {
                log.warn("미션 {} 비상 정지 기록 실패", run.missionId, e);
            }
        }
        if (stopFailure != null) throw stopFailure;
        return Map.of("stopped", true, "missionCancelled", run != null);
    }

    public Map<String, Object> active(long robotId) {
        Running run = runningByRobot.get(robotId);
        if (run == null) {
            return null;
        }
        Map<String, Object> m = new java.util.HashMap<>();
        m.put("missionId", run.missionId);
        m.put("currentPointId", run.currentPoint);
        m.put("cancelRequested", run.cancelRequested);
        m.put("holding", run.holding);
        return m;
    }

    // ------------------------------------------------------------- 실행
    private void execute(Running run, RobotAdapter a, List<Waypoint> wps) {
        long id = run.missionId;
        String finalState = "COMPLETED";
        String finalReason = null;
        try {
            repo.missionState(id, "RUNNING", null);
            List<String> problems = preflight(a);
            if (!problems.isEmpty()) {
                event(id, "PREFLIGHT_FAILED", Map.of("reasons", problems));
                for (int i = 0; i < wps.size(); i++) {
                    observation(id, wps.get(i), i, "UNABLE", "PREFLIGHT_FAILED",
                            "출발 전 검사 실패: " + String.join(", ", problems), null, null);
                }
                finalState = "FAILED";
                finalReason = String.join(", ", problems);
                return;
            }
            event(id, "PREFLIGHT_OK", Map.of());
            event(id, "STARTED", Map.of());
            int captured = 0;
            int unable = 0;
            for (int i = 0; i < wps.size(); i++) {
                Waypoint wp = wps.get(i);
                if (run.cancelRequested) {
                    break;
                }
                run.currentPoint = wp.pointId();
                event(id, "MOVING", Map.of("pointId", wp.pointId(), "code", wp.code(), "seq", i + 1));
                RobotAdapter.GoalStatus result = goTo(run, a, id + "-" + (i + 1), wp);
                if (run.cancelRequested || "CANCELED".equals(result.state())) {
                    break;
                }
                if (!"SUCCEEDED".equals(result.state())) {
                    String code = result.code() == null || result.code().isBlank() ? "NAV_FAILED" : result.code();
                    boolean blocked = "BLOCKED_NO_PATH".equals(code);
                    String why = (blocked ? "진입 불가: " : "도착 실패: ")
                            + (result.reason() == null || result.reason().isBlank() ? result.state() : result.reason());
                    event(id, blocked ? "ARRIVAL_BLOCKED" : "ARRIVAL_FAILED",
                            Map.of("pointId", wp.pointId(), "code", wp.code(), "reasonCode", code, "reason", why,
                                    "recoveries", result.recoveries()));
                    // 진입 불가(통로 막힘)는 로봇이 막힌 곳 가까이 가서 알게 되므로 그 자리 사진을 근거로 함께 올린다.
                    // 주변 여유 확인으로 회전을 건너뛰거나 중단하면 그 방향 그대로 찍는다.
                    byte[] evidence = null;
                    if (blocked) {
                        boolean checkClearance = registry.checkBeforeTurn(run.robotId);
                        String turnBlocked = checkClearance ? turnBlockedReason(a) : null;
                        if (turnBlocked == null) {
                            turnBlocked = faceToward(run, a, wp.x(), wp.y(), checkClearance);
                        }
                        if (run.cancelRequested) break;
                        if (turnBlocked != null) {
                            log.info("미션 {} 로봇 {}: {}. 진입 불가 사진을 현재 방향에서 촬영합니다",
                                    id, run.robotId, turnBlocked);
                        }
                        Thread.sleep(1500);   // 정지 후 영상 안정화
                        evidence = snapshotOrNull(a);
                    }
                    observation(id, wp, i, "UNABLE", code, why, a.mapView().pose(), evidence);
                    unable++;
                    continue;
                }
                event(id, "ARRIVED", result.detoured()
                        ? Map.of("pointId", wp.pointId(), "code", wp.code(), "detoured", true,
                        "recoveries", result.recoveries(), "reason", "경로상 장애물 우회")
                        : Map.of("pointId", wp.pointId(), "code", wp.code()));
                Thread.sleep(1500);   // 정지 후 영상 안정화
                byte[] img = null;
                String err = null;
                for (int k = 0; k < 3 && img == null; k++) {
                    try {
                        img = a.snapshot();
                    } catch (Exception e) {
                        err = e.getMessage();
                        Thread.sleep(700);
                    }
                }
                if (img == null) {
                    observation(id, wp, i, "UNABLE", "CAPTURE_FAILED", "촬영 실패: " + err, a.mapView().pose(), null);
                    unable++;
                } else {
                    observation(id, wp, i, "CAPTURED", null, null, a.mapView().pose(), img);
                    captured++;
                }
            }
            if (run.cancelRequested) {
                finalState = "CANCELLED";
                finalReason = run.cancelReason;
                event(id, "CANCELLED", Map.of("reason", String.valueOf(run.cancelReason)));
            } else {
                event(id, "COMPLETED", Map.of("captured", captured, "unable", unable));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finalState = "FAILED";
            finalReason = "interrupted";
        } catch (Exception e) {
            log.warn("mission {} failed", id, e);
            finalState = "FAILED";
            finalReason = String.valueOf(e.getMessage());
        } finally {
            if ("FAILED".equals(finalState) && finalReason != null && !finalReason.equals("interrupted")) {
                event(id, "MISSION_FAILED", Map.of("reason", finalReason));
            }
            try {
                a.teleop(0, 0);
            } catch (Exception ignored) {
                // 연결이 끊긴 경우
            }
            repo.missionState(id, finalState, finalReason);
            runningByRobot.remove(run.robotId, run);
            control.releaseMission(run.robotId);
        }
    }

    /**
     * 화재 출동: 투척 위치 후보(가까운 순)를 차례로 시도해 도착하면 HOLDING 으로 기다린다.
     * 기다리는 동안 inspection-service 가 사진을 받아 판독하고 투척을 명령한다. finish()·cancel() 이 오면 끝낸다.
     */
    private void executeResponse(Running run, RobotAdapter a, List<Waypoint> wps) {
        long id = run.missionId;
        String finalState = "FAILED";
        String finalReason = null;
        try {
            repo.missionState(id, "RUNNING", null);
            List<String> problems = preflight(a);
            if (!problems.isEmpty()) {
                event(id, "PREFLIGHT_FAILED", Map.of("reasons", problems));
                finalReason = "출발 전 검사 실패: " + String.join(", ", problems);
                return;
            }
            event(id, "PREFLIGHT_OK", Map.of());
            event(id, "STARTED", Map.of("kind", "RESPONSE"));
            Waypoint arrived = null;
            boolean lastWasCancel = false;
            for (int i = 0; i < wps.size() && arrived == null && !run.cancelRequested; i++) {
                Waypoint wp = wps.get(i);
                event(id, "MOVING", Map.of("code", wp.code(), "seq", i + 1, "x", wp.x(), "y", wp.y()));
                RobotAdapter.GoalStatus result = goTo(run, a, id + "-r" + (i + 1), wp);
                if (run.cancelRequested || "CANCELED".equals(result.state())) {
                    lastWasCancel = !run.cancelRequested;
                    break;
                }
                if ("SUCCEEDED".equals(result.state())) {
                    arrived = wp;
                } else {
                    String code = result.code() == null || result.code().isBlank() ? "NAV_FAILED" : result.code();
                    event(id, "BLOCKED_NO_PATH".equals(code) ? "ARRIVAL_BLOCKED" : "ARRIVAL_FAILED",
                            Map.of("code", wp.code(), "reasonCode", code,
                                    "reason", "투척 위치 " + (i + 1) + " 에 갈 수 없음: " + result.reason()));
                }
            }
            if (run.cancelRequested) {
                finalState = "CANCELLED";
                finalReason = run.cancelReason;
                event(id, "CANCELLED", Map.of("reason", String.valueOf(run.cancelReason)));
                return;
            }
            if (arrived == null) {
                finalReason = lastWasCancel ? "이동 목표가 밖에서 취소되었습니다(다른 쪽에서 로봇에 정지 · 취소를 보냄)"
                        : "투척 위치에 갈 수 없습니다(후보 " + wps.size() + "곳)";
                return;
            }
            Thread.sleep(1500);   // 정지 후 영상 안정화
            run.holding = true;
            repo.missionState(id, "HOLDING", null);
            event(id, "HOLDING", Map.of("x", arrived.x(), "y", arrived.y(), "yaw", arrived.yaw(), "code", arrived.code()));
            String[] fin = run.finish.get();     // inspection-service 가 끝내라고 할 때까지
            if ("CANCELLED".equals(fin[0])) {
                finalState = "CANCELLED";
                finalReason = fin[1];
                event(id, "CANCELLED", Map.of("reason", String.valueOf(fin[1])));
            } else if ("COMPLETED".equals(fin[0])) {
                finalState = "COMPLETED";
                event(id, "COMPLETED", Map.of("reason", String.valueOf(fin[1])));
            } else {
                finalReason = fin[1];
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finalReason = "interrupted";
        } catch (Exception e) {
            log.warn("response mission {} failed", id, e);
            finalReason = String.valueOf(e.getMessage());
        } finally {
            if ("FAILED".equals(finalState) && finalReason != null && !finalReason.equals("interrupted")) {
                event(id, "MISSION_FAILED", Map.of("reason", finalReason));
            }
            try {
                a.teleop(0, 0);
            } catch (Exception ignored) {
                // 연결이 끊긴 경우
            }
            repo.missionState(id, finalState, finalReason);
            runningByRobot.remove(run.robotId, run);
            control.releaseMission(run.robotId);
        }
    }

    /** HOLDING 중인 출동 미션을 끝낸다. result: COMPLETED / FAILED. */
    public Map<String, Object> finish(long missionId, String result, String reason) {
        var m = repo.mission(missionId).orElse(null);
        Running run = m == null ? null : runningByRobot.get(m.robotId());
        if (run == null || run.missionId != missionId) {
            return Map.of("applied", false, "state", m == null ? "UNKNOWN" : m.state());
        }
        if (!run.holding) {
            // 아직 투척 위치로 가는 중이다: 사건이 닫혔으므로 이동을 멈춘다(취소와 같은 경로)
            return cancel(missionId, reason);
        }
        run.finish.complete(new String[]{"COMPLETED".equals(result) ? "COMPLETED" : "FAILED", reason});
        return Map.of("applied", true);
    }

    /**
     * 조준 보정: 투척 위치에서 기다리는(HOLDING) 로봇을 제자리에서 deltaRad 만큼 돌린다(+ = 반시계).
     * Nav2 의 도착 방향 허용 오차(0.15rad)보다 작은 보정이라 목표로 보내지 않고, 회전 명령을 직접 내며
     * 오도메트리의 방향이 그만큼 바뀔 때까지 돈다(최대 8초). 실제로 돈 각도를 돌려준다.
     */
    public Map<String, Object> aim(long missionId, double deltaRad) {
        var m = repo.mission(missionId).orElse(null);
        Running run = m == null ? null : runningByRobot.get(m.robotId());
        if (run == null || run.missionId != missionId || !run.holding) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "투척 위치에서 대기 중인 미션이 아닙니다");
        }
        estops.check(run.robotId);
        RobotAdapter a = registry.adapter(run.robotId);
        boolean checkClearance = registry.checkBeforeTurn(run.robotId);
        if (checkClearance) {
            String reason = turnBlockedReason(a);
            if (reason != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, reason);
            }
        }
        return rotate(a, deltaRad, () -> run.cancelRequested, checkClearance, "미션 " + missionId);
    }

    /**
     * 거리 맞추기: 투척 위치에서 기다리는(HOLDING) 로봇을 정면으로 deltaM 만큼 곧게 움직인다(+ = 앞으로, 한 번에 최대 0.3m).
     * Nav2 의 도착 허용 오차(0.12m) 때문에 생긴 거리 차이를 라이다로 재서 맞출 때 쓴다. 오도메트리 거리로 멈추고(최대 8초),
     * 앞으로 갈 때 정면 장애물이 0.3m 안이면, 뒤로 갈 때 아무 쪽이든 0.18m 안이면 멈춘다. 실제로 움직인 거리를 돌려준다.
     */
    public Map<String, Object> advance(long missionId, double deltaM) {
        var m = repo.mission(missionId).orElse(null);
        Running run = m == null ? null : runningByRobot.get(m.robotId());
        if (run == null || run.missionId != missionId || !run.holding) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "투척 위치에서 대기 중인 미션이 아닙니다");
        }
        estops.check(run.robotId);
        RobotAdapter a = registry.adapter(run.robotId);
        var start = a.state().pose();
        if (start == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "로봇 위치(odom)를 알 수 없습니다");
        }
        double target = Math.max(-0.3, Math.min(0.3, deltaM));
        double moved = 0;
        String stopReason = null;
        long end = System.currentTimeMillis() + 8000;
        try {
            while (System.currentTimeMillis() < end && !run.cancelRequested) {
                if (target > 0) {
                    Double front = a.state().frontObstacleM();
                    if (front == null || front < 0.3) {
                        stopReason = front == null ? "라이다 정보 없음" : String.format(Locale.ROOT, "정면 장애물 %.2f m", front);
                        break;
                    }
                } else {
                    Double near = a.nearestObstacleM();
                    if (near == null || near < 0.18) {
                        stopReason = near == null ? "라이다 정보 없음" : String.format(Locale.ROOT, "가까운 장애물 %.2f m", near);
                        break;
                    }
                }
                var p = a.state().pose();
                double dx = p.x() - start.x();
                double dy = p.y() - start.y();
                // 처음 방향으로 나아간 거리(+ = 앞)
                moved = dx * Math.cos(start.yaw()) + dy * Math.sin(start.yaw());
                double left = target - moved;
                if (Math.abs(left) < 0.01) {
                    break;
                }
                a.teleop(Math.signum(left) * Math.max(0.03, Math.min(0.1, Math.abs(left) * 1.0)), 0);
                Thread.sleep(100);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            try {
                a.teleop(0, 0);
            } catch (RuntimeException e) {
                log.info("미션 {}: 거리 맞추기 정지 명령을 보내지 못했습니다 ({})", missionId, e.getMessage());
            }
        }
        try {
            Thread.sleep(400);          // 멈춘 뒤 미끄러진 만큼까지 재서 돌려준다
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        var p = a.state().pose();
        if (p != null) {
            moved = (p.x() - start.x()) * Math.cos(start.yaw()) + (p.y() - start.y()) * Math.sin(start.yaw());
        }
        Map<String, Object> out = new java.util.HashMap<>();
        out.put("requestedM", target);
        out.put("movedM", Math.round(moved * 1000) / 1000.0);
        if (stopReason != null) out.put("stopReason", stopReason);
        return out;
    }

    /**
     * 화재 위치 재기: 미션이 없는(순찰을 멈춘) 로봇을 제자리에서 deltaRad 만큼 돌린다(+ = 반시계).
     * 감지 직후 열화상 판을 사진 가운데에 두고 라이다로 거리를 재려고 쓴다. 조종 중(제어권)이면 돌리지 않는다.
     */
    public Map<String, Object> turnIdle(long robotId, double deltaRad) {
        AtomicLong stops = stopCounts.computeIfAbsent(robotId, id -> new AtomicLong());
        long before = stops.get();
        estops.check(robotId);
        if (runningByRobot.containsKey(robotId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "로봇이 미션을 수행 중입니다");
        }
        var lease = control.holder(robotId);
        if (lease != null && "USER".equals(lease.kind())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "사용자가 조종 중입니다");
        }
        RobotAdapter a = registry.adapter(robotId);
        boolean checkClearance = registry.checkBeforeTurn(robotId);
        if (checkClearance) {
            String reason = turnBlockedReason(a);
            if (reason != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, reason);
            }
        }
        var result = rotate(a, deltaRad, () -> stops.get() != before || estops.stopped(robotId) || runningByRobot.containsKey(robotId),
                checkClearance, "로봇 " + robotId);
        estops.check(robotId);  // 정지로 끊긴 회전을 위치 재기 완료로 세지 않는다.
        return result;
    }

    /** 오도메트리 방향이 target 만큼 바뀔 때까지 제자리 회전(최대 8초, 한 번에 최대 약 34°). 실제로 돈 각도를 돌려준다. */
    private Map<String, Object> rotate(RobotAdapter a, double deltaRad, java.util.function.BooleanSupplier cancelled,
                                       boolean checkClearance, String who) {
        var start = a.state().pose();
        if (start == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "로봇 방향(odom)을 알 수 없습니다");
        }
        double target = Math.max(-0.6, Math.min(0.6, deltaRad));       // 한 번에 최대 약 34°
        double turned = 0;
        String stopReason = null;
        long end = System.currentTimeMillis() + 8000;
        try {
            while (System.currentTimeMillis() < end && !cancelled.getAsBoolean()) {
                if (checkClearance) {
                    stopReason = turnBlockedReason(a);
                    if (stopReason != null) {
                        break;
                    }
                }
                var p = a.state().pose();
                turned = yawChange(start, p);
                double left = target - turned;
                if (Math.abs(left) < 0.02) {
                    break;
                }
                if (cancelled.getAsBoolean()) break;
                a.teleop(0, Math.signum(left) * Math.max(0.12, Math.min(0.4, Math.abs(left) * 1.5)));
                if (cancelled.getAsBoolean()) break;
                Thread.sleep(100);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            try {
                a.teleop(0, 0);
            } catch (RuntimeException e) {
                if (stopReason == null) throw e;
                // 연결이 끊기면 정지는 로봇 측 워치독에 맡기고 중단 결과를 반환한다.
                log.info("{}: 회전 정지 명령을 보내지 못했습니다 ({})", who, e.getMessage());
            }
        }
        try {
            Thread.sleep(400);          // 멈춘 뒤 관성으로 더 돈 만큼까지 재서 돌려준다
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        var stopped = a.state().pose();
        if (stopped != null) turned = yawChange(start, stopped);
        if (stopReason != null) {
            return Map.of("requestedRad", target, "turnedRad", Math.round(turned * 1000) / 1000.0, "stopReason", stopReason);
        }
        return Map.of("requestedRad", target, "turnedRad", Math.round(turned * 1000) / 1000.0);
    }

    private static double yawChange(RobotAdapter.Pose start, RobotAdapter.Pose current) {
        double delta = current.yaw() - start.yaw();
        return Math.atan2(Math.sin(delta), Math.cos(delta));
    }

    /** 회전할 여유가 없으면 그 이유를, 여유가 있으면 null을 돌려준다. */
    private static String turnBlockedReason(RobotAdapter a) {
        Double nearest = a.nearestObstacleM();
        if (nearest == null) return "라이다 정보 없음";
        if (nearest >= TURN_CLEARANCE_M) return null;
        return String.format(Locale.ROOT, "회전 여유 부족 (가장 가까운 장애물 %.3f m, 기준 %.2f m)", nearest, TURN_CLEARANCE_M);
    }

    /** 로봇이 지금 하는 미션 ID(없으면 null). 투척 결과를 그 미션의 사건 기록으로 보낼 때 쓴다. */
    public Long activeMissionId(long robotId) {
        Running run = runningByRobot.get(robotId);
        return run == null ? null : run.missionId;
    }

    /** 종료·취소 요청을 받으면 목록에서 빠지기 전에도 진행 중으로 보지 않는다. */
    public boolean isHoldingMission(long robotId, long missionId) {
        Running run = runningByRobot.get(robotId);
        return run != null && run.missionId == missionId && run.holding && !run.cancelRequested && !run.finish.isDone();
    }

    /** 미션의 사건 기록을 보고한다(outbox 경유). */
    public void report(long missionId, String type, Map<String, ?> detail) {
        event(missionId, type, detail);
    }

    private List<String> preflight(RobotAdapter a) {
        List<String> p = new ArrayList<>();
        var s = a.state();
        if (!s.connected()) {
            p.add("로봇 연결 끊김");
            return p;
        }
        Long odom = s.ageMs().get("odom");
        if (odom == null || odom > 2000) {
            p.add("위치(odom) 수신 없음");
        }
        Long cam = s.ageMs().get("camera");
        if (cam == null || cam > 5000) {
            p.add("카메라 수신 없음");
        }
        if (Boolean.FALSE.equals(s.navReady())) {
            p.add("주행 시스템(Nav2) 준비 안 됨");
        } else if (Boolean.FALSE.equals(s.localized())) {
            p.add("위치 추정 안 됨");
        }
        return p;
    }

    private void waitForRoute(Running run, RobotAdapter a, String goalId, Waypoint wp) throws InterruptedException {
        if (run.cancelRequested) return;
        long held = System.currentTimeMillis();
        boolean yielding = yields(run.robotId);
        while (!run.cancelRequested) {
            long waited = System.currentTimeMillis() - held;
            // 목적지에 다른 로봇이 서 있으면(어느 로봇이든) 비킬 때까지 최대 3분 기다린다
            // 양보하는 로봇(Nano)은 기다리지 않고 출발한다: 서로의 지점을 바꾸는 경우 둘 다 기다리면 3분간 막힌다.
            // Nano 는 가는 길에 상대 로봇을 보고 서서 기다린다(양보 주행).
            String who = !yielding && waited < OCCUPIED_MAX_MS ? goalOccupied(run.robotId, wp.x(), wp.y()) : null;
            String why = "goal";
            if (who == null && yielding && waited < HOLD_MAX_MS) {
                RobotAdapter.Pose p = a.mapView().pose();
                who = p == null ? null : routeConflict(run.robotId, p.x(), p.y(), wp.x(), wp.y());
                why = "route";
            }
            if (who == null || run.cancelRequested) {
                break;
            }
            if (waited % 10_000 < 1000) {
                log.info("mission {}: holding goal {} ({} {})", run.missionId, goalId, who, why);
            }
            Thread.sleep(1000);
        }
    }

    /** 전송과 취소가 엇갈리면 먼저 보낸 취소가 목표보다 일찍 도착했을 수 있다. */
    private static boolean sendMissionGoal(Running run, RobotAdapter a, String goalId, Waypoint wp) {
        if (run.cancelRequested) return false;
        try {
            a.sendGoal(goalId, wp.x(), wp.y(), wp.yaw(), wp.exitZone());
        } finally {
            if (run.cancelRequested) cancelSentGoal(a, goalId);
        }
        return !run.cancelRequested;
    }

    private static void cancelSentGoal(RobotAdapter a, String goalId) {
        try {
            a.cancelGoal(goalId);
        } catch (RuntimeException e) {
            log.warn("전송 직후 목표 {} 취소 실패", goalId, e);
        }
    }

    private RobotAdapter.GoalStatus goTo(Running run, RobotAdapter a, String goalId, Waypoint wp) throws Exception {
        CompletableFuture<RobotAdapter.GoalStatus> done = new CompletableFuture<>();
        run.waits.put(goalId, done);
        run.currentGoal = goalId;
        try {
            waitForRoute(run, a, goalId, wp);
            if (run.cancelRequested) return new RobotAdapter.GoalStatus(goalId, "CANCELED", run.cancelReason);
            long start = System.currentTimeMillis();
            reserve(run.robotId, wp.x(), wp.y(), null);
            if (!sendMissionGoal(run, a, goalId, wp)) {
                return new RobotAdapter.GoalStatus(goalId, "CANCELED", run.cancelReason);
            }
            // 목표 메시지가 유실될 수 있으므로 ACTIVE 응답이 올 때까지 같은 목표를 다시 보낸다.
            // 로봇 측은 같은 goalId 를 새 목표로 취급하지 않는다.
            while (true) {
                try {
                    return done.get(3, TimeUnit.SECONDS);
                } catch (TimeoutException te) {
                    if (run.cancelRequested) return new RobotAdapter.GoalStatus(goalId, "CANCELED", run.cancelReason);
                    if (System.currentTimeMillis() - start > GOAL_TIMEOUT_MS) {
                        a.cancelGoal(goalId);
                        return new RobotAdapter.GoalStatus(goalId, "ABORTED", "시간 초과", "TIMEOUT", false, 0);
                    }
                    if (!run.activeSeen.containsKey(goalId) && !sendMissionGoal(run, a, goalId, wp)) {
                        return new RobotAdapter.GoalStatus(goalId, "CANCELED", run.cancelReason);
                    }
                }
            }
        } finally {
            run.waits.remove(goalId);
            run.currentGoal = null;
            reservations.remove(run.robotId);
        }
    }

    // ------------------------------------------------------------- 지도에서 찍은 목적지로 이동 (제어권 필요)
    public Map<String, Object> goTo(long robotId, long userId, double x, double y, double yaw) {
        AtomicLong stops = stopCounts.computeIfAbsent(robotId, id -> new AtomicLong());
        long before = stops.get();
        estops.check(robotId);
        if (runningByRobot.containsKey(robotId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "점검 작업 중에는 지도 이동을 할 수 없습니다");
        }
        if (!control.isHolder(robotId, userId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "제어권을 먼저 획득하세요");
        }
        RobotAdapter adapter = registry.adapter(robotId);
        var state = adapter.state();
        if (!state.connected() || !Boolean.TRUE.equals(state.navReady()) || !Boolean.TRUE.equals(state.localized())
                || adapter.mapInfo() == null || adapter.mapView().pose() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "연결, 지도, Nav2와 현재 위치를 확인하세요");
        }
        cancelManual(robotId);
        String goalId = "manual-" + java.util.UUID.randomUUID();
        Map<String, Object> g = Map.of("goalId", goalId, "x", x, "y", y, "yaw", yaw,
                "state", "SENT", "reason", "");
        manualGoals.put(robotId, g);
        if (stops.get() != before || estops.stopped(robotId)) {
            manualGoals.replace(robotId, g, manualState(g, "CANCELED", "비상 정지"));
            return manualGoals.get(robotId);
        }
        RobotAdapter.Pose from = adapter.mapView().pose();
        String who = yields(robotId) ? routeConflict(robotId, from.x(), from.y(), x, y) : null;
        if (who != null) {                  // 다른 로봇 경로와 겹침: 보류했다가 releaseHeld 가 보낸다
            var held = manualState(g, "HELD", who + " 경로와 겹쳐 대기 중");
            held.put("heldSince", System.currentTimeMillis());
            manualGoals.replace(robotId, g, held);
            control.touch(robotId, userId);
            return manualGoals.get(robotId);
        }
        try {
            sendManualGoal(robotId, adapter, g, x, y, yaw);
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "로봇으로 목표를 전송하지 못했습니다", e);
        }
        control.touch(robotId, userId);
        return manualGoals.get(robotId);
    }

    // 공개한 지도 목표는 직접 수정하지 않고 상태와 사유를 함께 교체한다.
    private static Map<String, Object> manualState(Map<String, Object> g, String state, String reason) {
        var next = new HashMap<>(g);
        next.put("state", state);
        next.put("reason", reason);
        return next;
    }

    private void sendManualGoal(long robotId, RobotAdapter adapter, Map<String, Object> g,
                                double x, double y, double yaw) {
        String goalId = (String) g.get("goalId");
        if (manualGoals.get(robotId) != g) return;
        try {
            adapter.sendGoal(goalId, x, y, yaw);
        } catch (RuntimeException e) {
            manualGoals.replace(robotId, g, manualState(g, "ABORTED", "로봇으로 목표를 전송하지 못했습니다"));
            throw e;
        } finally {
            var current = manualGoals.get(robotId);
            if (!goalId.equals(current.get("goalId")) || "CANCELED".equals(current.get("state"))) {
                cancelSentGoal(adapter, goalId);
            }
        }
        reserve(robotId, x, y, goalId);
    }

    private String mapOf(long robotId) {
        var b = registry.mappedAdapterOrNull(robotId);
        return b == null ? null : b.map();
    }

    /** 점 p 와 선분 ab 의 거리 */
    static double pointSeg(double px, double py, double ax, double ay, double bx, double by) {
        double dx = bx - ax, dy = by - ay, l2 = dx * dx + dy * dy;
        double t = l2 == 0 ? 0 : Math.max(0, Math.min(1, ((px - ax) * dx + (py - ay) * dy) / l2));
        return Math.hypot(px - (ax + t * dx), py - (ay + t * dy));
    }

    /** 두 선분의 거리(교차하면 0) */
    static double segSeg(double ax, double ay, double bx, double by, double cx, double cy, double dx, double dy) {
        double d1 = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax), d2 = (bx - ax) * (dy - ay) - (by - ay) * (dx - ax);
        double d3 = (dx - cx) * (ay - cy) - (dy - cy) * (ax - cx), d4 = (dx - cx) * (by - cy) - (dy - cy) * (bx - cx);
        if (d1 * d2 < 0 && d3 * d4 < 0) {
            return 0;
        }
        return Math.min(Math.min(pointSeg(ax, ay, cx, cy, dx, dy), pointSeg(bx, by, cx, cy, dx, dy)),
                Math.min(pointSeg(cx, cy, ax, ay, bx, by), pointSeg(dx, dy, ax, ay, bx, by)));
    }

    /** 새 직선(f → t)이 같은 지도 다른 로봇의 예약 · 계획 경로와 겹치면 그 로봇 이름, 아니면 null */
    /** 목적지에 서 있는 같은 지도의 다른 로봇 이름(없으면 null). 그 자리로 보내면 "경로 없음"으로 바로 실패한다. */
    static final double OCCUPIED_M = 0.5;
    static final long OCCUPIED_MAX_MS = 180_000;

    String goalOccupied(long robotId, double tx, double ty) {
        String map = mapOf(robotId);
        if (map == null || map.isBlank()) {
            return null;
        }
        for (RobotRepository.Robot r : repo.robots()) {
            if (r.robotId() == robotId || !r.enabled() || !map.equals(mapOf(r.robotId()))) {
                continue;
            }
            RobotAdapter other = registry.adapterOrNull(r.robotId());
            try {
                RobotAdapter.Pose p = other == null ? null : other.mapView().pose();
                if (p != null && Math.hypot(p.x() - tx, p.y() - ty) < OCCUPIED_M) {
                    return r.name();
                }
            } catch (RuntimeException ignored) {
                // 연결되지 않은 로봇
            }
        }
        return null;
    }

    String routeConflict(long robotId, double fx, double fy, double tx, double ty) {
        String map = mapOf(robotId);
        if (map == null || map.isBlank()) {
            return null;
        }
        for (RobotRepository.Robot r : repo.robots()) {
            if (r.robotId() == robotId || !r.enabled() || !map.equals(mapOf(r.robotId()))) {
                continue;
            }
            Reservation res = reservations.get(r.robotId());
            if (res != null && map.equals(res.map())
                    && segSeg(fx, fy, tx, ty, res.fx(), res.fy(), res.tx(), res.ty()) < RESERVE_GAP_M) {
                return r.name();
            }
            RobotAdapter other = registry.adapterOrNull(r.robotId());
            if (other == null) {
                continue;
            }
            try {
                List<double[]> path = other.mapView().path();
                for (int i = 1; path != null && i < path.size(); i++) {
                    double[] a = path.get(i - 1), b = path.get(i);
                    if (segSeg(fx, fy, tx, ty, a[0], a[1], b[0], b[1]) < RESERVE_GAP_M) {
                        return r.name();
                    }
                }
            } catch (RuntimeException ignored) {
                // 연결되지 않은 로봇
            }
        }
        return null;
    }

    /** 양보하는 로봇: config "keepoutForOthers" 가 켜진 로봇(JetBot Nano). 이 로봇의 목표만 보류한다 —
     *  다른 로봇(터틀봇)은 예약과 상관없이 바로 출발해 동시 점검이 멈추지 않는다. */
    boolean yields(long robotId) {
        return repo.robot(robotId).map(r -> {
            try {
                return om.readTree(r.config()).path("keepoutForOthers").asBoolean(false);
            } catch (java.io.IOException e) {
                return false;
            }
        }).orElse(false);
    }

    private void reserve(long robotId, double tx, double ty, String manualId) {
        String map = mapOf(robotId);
        RobotAdapter.Pose p = null;
        try {
            p = registry.adapter(robotId).mapView().pose();
        } catch (RuntimeException ignored) {
            // 위치 없음
        }
        if (map != null) {
            var next = new Reservation(map, p == null ? tx : p.x(), p == null ? ty : p.y(), tx, ty);
            if (manualId == null) {
                reservations.put(robotId, next);
                return;
            }
            // 전송 중 취소·종료된 지도 목표의 예약을 되살리지 않는다.
            reservations.compute(robotId, (id, previous) -> {
                var current = manualGoals.get(id);
                return manualId.equals(current.get("goalId")) && Set.of("SENT", "ACTIVE").contains(current.get("state"))
                        ? next : previous;
            });
        }
    }

    public Map<String, Object> reservationsView() {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        reservations.forEach((id, r) -> out.put(String.valueOf(id), r));
        return out;
    }

    /** 보류한 지도 이동 목표: 겹침이 풀렸거나 오래 기다렸으면 보낸다 */
    @Scheduled(fixedDelay = 1000)
    void releaseHeld() {
        for (var e : manualGoals.entrySet()) {
            long robotId = e.getKey();
            Map<String, Object> g = e.getValue();
            if (!"HELD".equals(g.get("state"))) {
                continue;
            }
            double x = (Double) g.get("x"), y = (Double) g.get("y"), yaw = (Double) g.get("yaw");
            long since = (Long) g.get("heldSince");
            RobotAdapter adapter;
            RobotAdapter.Pose p;
            try {
                adapter = registry.adapter(robotId);
                p = adapter.mapView().pose();
            } catch (RuntimeException ex) {
                continue;
            }
            String who = p == null ? null : routeConflict(robotId, p.x(), p.y(), x, y);
            if (who != null && System.currentTimeMillis() - since < HOLD_MAX_MS) {
                manualGoals.replace(robotId, g, manualState(g, "HELD",
                        who + " 경로와 겹쳐 대기 중 (" + (System.currentTimeMillis() - since) / 1000 + "초)"));
                continue;
            }
            var sent = manualState(g, "SENT", who == null ? "" : "대기 시간 초과로 전송(로봇끼리 비킴)");
            if (!manualGoals.replace(robotId, g, sent)) continue;
            try {
                sendManualGoal(robotId, adapter, sent, x, y, yaw);
            } catch (RuntimeException ex) {
                log.warn("로봇 {} 보류 목표 전송 실패", robotId, ex);
            }
        }
    }

    // ------------------------------------------------------------- 지도에서 찍은 초기 위치 (제어권 필요)
    /** 실물 로봇은 사람이 초기 위치를 줘야 위치 추정을 시작한다(rviz 대신 웹 관제 지도에서). Nav2 준비 · 위치 추정은 묻지 않는다. */
    public Map<String, Object> setInitialPose(long robotId, long userId, double x, double y, double yaw) {
        if (runningByRobot.containsKey(robotId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "점검 작업 중에는 초기 위치를 바꿀 수 없습니다");
        }
        if (!control.isHolder(robotId, userId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "제어권을 먼저 획득하세요");
        }
        RobotAdapter adapter = registry.adapter(robotId);
        if (!adapter.state().connected() || adapter.mapInfo() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "로봇 연결과 지도를 확인하세요");
        }
        cancelManual(robotId);
        try {
            adapter.setInitialPose(x, y, yaw);
        } catch (UnsupportedOperationException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "로봇으로 초기 위치를 전송하지 못했습니다", e);
        }
        control.touch(robotId, userId);
        return Map.of("x", x, "y", y, "yaw", yaw, "sent", true);
    }

    /** 보류 해제와 겹치면 새 상태로 다시 시도한다. 이미 전송 중인 목표만 취소 전송이 필요하다. */
    private String markManualCancelled(long robotId, String reason) {
        while (true) {
            var g = manualGoals.get(robotId);
            if (g == null || !Set.of("HELD", "SENT", "ACTIVE").contains(g.get("state"))) return null;
            if (!manualGoals.replace(robotId, g, manualState(g, "CANCELED", reason))) continue;
            if ("HELD".equals(g.get("state"))) return null;
            reservations.remove(robotId);
            return (String) g.get("goalId");
        }
    }

    public void cancelManual(long robotId) {
        String goalId = markManualCancelled(robotId, "취소 요청");
        if (goalId != null) {
            try {
                registry.adapter(robotId).cancelGoal(goalId);
            } catch (Exception ignored) {
                // 연결이 끊긴 경우
            }
        }
    }

    public Map<String, Object> manualGoal(long robotId) {
        return manualGoals.get(robotId);
    }

    private void onGoalStatus(long robotId, RobotAdapter.GoalStatus s) {
        if (s.goalId() != null && s.goalId().startsWith("manual-")) {
            while (true) {
                var g = manualGoals.get(robotId);
                if (g == null || !s.goalId().equals(g.get("goalId")) || "CANCELED".equals(g.get("state"))) return;
                var next = manualState(g, s.state(), s.reason() == null ? "" : s.reason());
                next.put("code", s.code() == null ? "" : s.code());
                if (!manualGoals.replace(robotId, g, next)) continue;
                if (!Set.of("SENT", "ACTIVE").contains(s.state())) {
                    reservations.remove(robotId);
                }
                return;
            }
        }
        Running run = runningByRobot.get(robotId);
        if (run == null || s.goalId() == null) {
            return;
        }
        if ("ACTIVE".equals(s.state())) {
            run.activeSeen.put(s.goalId(), true);
            return;
        }
        var f = run.waits.get(s.goalId());
        if (f != null) {
            f.complete(s);
        }
    }

    // ------------------------------------------------------------- 보고
    private void event(long missionId, String type, Map<String, ?> detail) {
        ObjectNode p = om.createObjectNode().put("type", type).put("occurredAt", Instant.now().toString());
        p.set("detail", om.valueToTree(detail));
        repo.enqueue(missionId, "EVENT", p.toString(), null);
    }

    /**
     * 제자리에서 (tx, ty) 쪽을 보도록 돈다(전진 없음). 원격 조종과 같은 속도 명령(/cmd_vel_teleop)을 쓰고, 끝나면 반드시 정지 명령을 보낸다.
     * 막힌 직후에는 Nav2 의 복구 동작(제자리 회전 등)이 취소와 엇갈려 몇 초 더 돌 수 있다 → 그 명령과 섞이지 않게
     * 먼저 로봇이 멈출 때까지(방향이 STILL_MS 동안 그대로) 기다린 뒤 돌고, 돈 뒤 잠깐 기다려 방향이 맞는지 다시 본다(최대 3번).
     * 각 회차의 목표 방향은 지도에서 구하고, 회전 중에는 연속적인 오도메트리 각도로 남은 회전을 추적한다.
     * 위치를 모르거나 라이다 확인을 통과하지 못하면 회전을 멈추고 이유를 돌려준다.
     */
    private static String faceToward(Running run, RobotAdapter a, double tx, double ty, boolean checkClearance) throws InterruptedException {
        final long STILL_MS = 800;
        try {
            for (int round = 0; round < 3; round++) {
                if (run.cancelRequested) return null;
                waitStill(run, a, STILL_MS, 5000);
                if (run.cancelRequested) return null;
                RobotAdapter.Pose mapPose = a.mapView().pose();
                if (mapPose == null) {
                    return "최근 지도 위치 없음";
                }
                double turn = headingError(mapPose, tx, ty);
                if (!Double.isFinite(turn)) {
                    return "지도에서 목표 방향을 계산할 수 없음";
                }
                if (Math.abs(turn) < 0.1) {
                    return null;
                }
                RobotAdapter.Pose startOdom = a.state().pose();
                if (startOdom == null || !Double.isFinite(startOdom.yaw())) {
                    return "오도메트리 방향 없음";
                }
                double targetOdomYaw = startOdom.yaw() + turn;
                long end = System.currentTimeMillis() + 8000;
                while (System.currentTimeMillis() < end) {
                    if (run.cancelRequested) return null;
                    if (checkClearance) {
                        String reason = turnBlockedReason(a);
                        if (reason != null) return reason;
                    }
                    RobotAdapter.Pose odom = a.state().pose();
                    if (odom == null || !Double.isFinite(odom.yaw())) {
                        return "오도메트리 방향 없음";
                    }
                    double remaining = targetOdomYaw - odom.yaw();
                    double err = Math.atan2(Math.sin(remaining), Math.cos(remaining));
                    if (Math.abs(err) < 0.08) {
                        break;
                    }
                    if (run.cancelRequested) return null;
                    a.teleop(0, Math.copySign(Math.max(0.2, Math.min(0.6, Math.abs(err))), err));
                    if (run.cancelRequested) return null;
                    Thread.sleep(100);
                }
                a.teleop(0, 0);
            }
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            log.warn("목적지 쪽으로 돌지 못함: {}", e.getMessage());
        } finally {
            try {
                a.teleop(0, 0);
            } catch (Exception ignored) {
                // 연결이 끊긴 경우 로봇 측 워치독이 정지시킨다
            }
        }
        return null;
    }

    /** 같은 지도 위의 목표와 로봇 자세로 회전할 각도(rad, -π ~ π)를 구한다. */
    private static double headingError(RobotAdapter.Pose mapPose, double tx, double ty) {
        double err = Math.atan2(ty - mapPose.y(), tx - mapPose.x()) - mapPose.yaw();
        return Math.atan2(Math.sin(err), Math.cos(err));
    }

    /** 로봇 방향이 stillMs 동안 0.03rad 넘게 바뀌지 않을 때까지 기다린다(최대 maxMs). */
    private static void waitStill(Running run, RobotAdapter a, long stillMs, long maxMs) throws InterruptedException {
        long end = System.currentTimeMillis() + maxMs, since = System.currentTimeMillis();
        RobotAdapter.Pose last = a.state().pose();
        while (!run.cancelRequested && System.currentTimeMillis() < end) {
            Thread.sleep(150);
            if (run.cancelRequested) return;
            RobotAdapter.Pose p = a.state().pose();
            if (p == null || last == null) {
                return;
            }
            double d = Math.atan2(Math.sin(p.yaw() - last.yaw()), Math.cos(p.yaw() - last.yaw()));
            if (Math.abs(d) > 0.03 || Math.hypot(p.x() - last.x(), p.y() - last.y()) > 0.02) {
                since = System.currentTimeMillis();
                last = p;
            } else if (System.currentTimeMillis() - since >= stillMs) {
                return;
            }
        }
    }

    /** 카메라 한 장(세 번까지 다시 시도). 끝내 못 찍으면 null — 근거 사진이 없을 뿐 관측은 그대로 올린다. */
    private static byte[] snapshotOrNull(RobotAdapter a) throws InterruptedException {
        for (int k = 0; k < 3; k++) {
            try {
                return a.snapshot();
            } catch (Exception e) {
                log.warn("근거 사진 촬영 실패({}회): {}", k + 1, e.getMessage());
                Thread.sleep(700);
            }
        }
        return null;
    }

    private void observation(long missionId, Waypoint wp, int seq, String status, String reasonCode, String reason,
                             RobotAdapter.Pose pose, byte[] image) {
        ObjectNode p = om.createObjectNode().put("pointId", wp.pointId()).put("seq", seq + 1).put("status", status)
                .put("capturedAt", Instant.now().toString());
        if (reason != null) {
            p.put("reason", reason);
        }
        if (reasonCode != null) {
            p.put("reasonCode", reasonCode);
        }
        if (pose != null) {
            p.put("poseX", pose.x()).put("poseY", pose.y()).put("poseYaw", pose.yaw());
        }
        repo.enqueue(missionId, "OBSERVATION", p.toString(), image);
    }

    public static List<Waypoint> parseWaypoints(JsonNode arr) {
        List<Waypoint> list = new ArrayList<>();
        arr.forEach(n -> {
            JsonNode z = n.path("exitZone");
            double[] zone = z.isArray() && z.size() == 4
                    ? new double[]{z.get(0).asDouble(), z.get(1).asDouble(), z.get(2).asDouble(), z.get(3).asDouble()} : null;
            list.add(new Waypoint(n.path("pointId").asLong(), n.path("code").asText(""),
                    n.path("x").asDouble(), n.path("y").asDouble(), n.path("yaw").asDouble(),
                    n.path("action").asText("CAPTURE"), zone));
        });
        return list;
    }
}
