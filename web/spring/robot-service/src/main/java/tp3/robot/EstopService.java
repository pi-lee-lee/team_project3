package tp3.robot;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 정지 표시는 DB나 로봇 응답을 기다리지 않는다. 저장과 해제만 로봇별로 순서를 맞춘다. */
@Service
@DependsOnDatabaseInitialization
public class EstopService {
    private static final Logger log = LoggerFactory.getLogger(EstopService.class);
    static final String MESSAGE = "비상 정지 중입니다. 관제 화면에서 해제한 다음 다시 시도하세요";

    public record Info(String by, Instant at, boolean sent) {}

    static final class Stop {
        volatile Info info;
        volatile boolean stopping;
        volatile boolean resend;
        volatile boolean unsaved;
        final AtomicBoolean busy = new AtomicBoolean();

        Stop(Info info, boolean stopping) {
            this.info = info;
            this.stopping = stopping;
            this.resend = !stopping;  // 재시작으로 복원한 정지는 바로 다시 보낸다.
        }

        /** 전송에 성공해도 로봇이 못 받았을 수 있어, 첫 시도 뒤에는 해제할 때까지 계속 보낸다. */
        void attempted(boolean sent) {
            info = new Info(info.by(), info.at(), sent);
            resend = true;
        }
    }

    private final ConcurrentHashMap<Long, Stop> stops = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Object> locks = new ConcurrentHashMap<>();
    // 보고 전송이나 DB 조회가 공용 스케줄러를 점유해도 정지 재전송은 별도로 실행한다.
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("estop").factory());
    private final JdbcClient jdbc;
    private final RobotRegistry registry;

    public EstopService(JdbcClient jdbc, RobotRegistry registry) {
        this.jdbc = jdbc;
        this.registry = registry;
    }

    @PostConstruct
    void load() {
        jdbc.sql("SELECT robot_id, stopped_by, stopped_at FROM robot_estop")
                .query((rs, i) -> {
                    var info = new Info(rs.getString("stopped_by"), rs.getTimestamp("stopped_at").toInstant(), false);
                    return java.util.Map.entry(rs.getLong("robot_id"), new Stop(info, false));
                }).list().forEach(e -> stops.put(e.getKey(), e.getValue()));
        timer.scheduleAtFixedRate(this::resend, 1, 1, TimeUnit.SECONDS);
    }

    @PreDestroy
    void close() {
        timer.shutdownNow();
    }

    Info info(long id) {
        Stop s = stops.get(id);
        return s == null ? null : s.info;
    }

    boolean stopped(long id) {
        return stops.containsKey(id);
    }

    void check(long id) {
        if (stopped(id)) throw new ResponseStatusException(HttpStatus.CONFLICT, MESSAGE);
    }

    Stop mark(long id, String by) {
        Stop s = new Stop(new Info(by, Instant.now(), false), true);
        stops.put(id, s);
        return s;
    }

    void complete(long id, Stop s) {
        try {
            save(id, s);
        } finally {
            s.stopping = false;
        }
    }

    private void save(long id, Stop s) {
        synchronized (locks.computeIfAbsent(id, k -> new Object())) {
            if (stops.get(id) != s) return;
            try {
                jdbc.sql("""
                        INSERT INTO robot_estop (robot_id, stopped_by, stopped_at) VALUES (?, ?, ?)
                        ON CONFLICT (robot_id) DO UPDATE SET stopped_by = excluded.stopped_by,
                                                           stopped_at = excluded.stopped_at""")
                        .params(id, s.info.by(), Timestamp.from(s.info.at())).update();
                s.unsaved = false;
            } catch (RuntimeException e) {
                s.unsaved = true;
                log.error("로봇 {} 비상 정지 저장 실패, 메모리 정지 유지", id, e);
            }
        }
    }

    void release(long id) {
        Stop s = stops.get(id);
        if (s == null) return;
        boolean stopping = s.stopping;
        synchronized (locks.computeIfAbsent(id, k -> new Object())) {
            if (stops.get(id) == s) {
                // 재전송 중이면 그 결과까지 보고 해제한다.
                synchronized (s) {
                    if (!s.info.sent()) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT,
                                "로봇에 정지 명령을 보낼 수 없어 해제할 수 없습니다. 로봇이 다시 연결되면 자동으로 보냅니다");
                    }
                    if (stopping) throw new ResponseStatusException(HttpStatus.CONFLICT, "비상 정지 처리 중입니다");
                    try {
                        jdbc.sql("DELETE FROM robot_estop WHERE robot_id = ?").param(id).update();
                    } catch (RuntimeException e) {
                        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "비상 정지를 해제하지 못했습니다", e);
                    }
                    // 삭제 중 들어온 새 정지는 지우지 않는다. 새 요청의 저장은 바깥 잠금 뒤에 실행된다.
                    stops.remove(id, s);
                }
            }
            check(id);
        }
    }

    @Scheduled(fixedDelay = 1000)
    void retrySave() {
        stops.forEach((id, s) -> {
            if (s.unsaved) save(id, s);
        });
    }

    private void resend() {
        stops.forEach((id, s) -> {
            if (!s.resend || !s.busy.compareAndSet(false, true)) return;
            // 한 로봇의 연결 지연이 다른 로봇의 정지나 예약 실행을 막지 않게 한다.
            Thread.startVirtualThread(() -> {
                try {
                    synchronized (s) {
                        if (stops.get(id) != s) return;
                        boolean sent = false;
                        try {
                            registry.adapter(id).stop();
                            sent = true;
                        } catch (RuntimeException e) {
                            log.debug("로봇 {} 정지 재전송 실패", id, e);
                        }
                        s.attempted(sent);
                    }
                } finally {
                    s.busy.set(false);
                }
            });
        });
    }
}
