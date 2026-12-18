package tp3.robot;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tp3.robot.adapter.MockRobotAdapter;
import tp3.robot.adapter.RobotAdapter;
import tp3.robot.adapter.RosbridgeRobotAdapter;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/** 등록된 로봇마다 어댑터를 하나씩 만들어 유지한다. 설정이 바뀌면 어댑터를 새로 만든다. */
@Component
public class RobotRegistry {

    private static final Logger log = LoggerFactory.getLogger(RobotRegistry.class);

    private final RobotRepository repo;
    private final ObjectMapper om = new ObjectMapper();
    private final Map<Long, RobotAdapter> adapters = new ConcurrentHashMap<>();
    private final Map<Long, String> maps = new ConcurrentHashMap<>();
    private final Map<Long, Boolean> physicalByRobot = new ConcurrentHashMap<>();

    /** physical이 불리언 true일 때만 서버 자동 회전 전과 도중에 라이다를 확인한다. */
    public boolean checkBeforeTurn(long robotId) {
        return Boolean.TRUE.equals(physicalByRobot.get(robotId));
    }

    record MappedAdapter(RobotAdapter adapter, String map) {}

    synchronized MappedAdapter mappedAdapter(long id) {
        return new MappedAdapter(adapter(id), maps.get(id));
    }

    synchronized MappedAdapter mappedAdapterOrNull(long id) {
        return new MappedAdapter(adapterOrNull(id), maps.get(id));
    }

    RobotAdapter adapterOnMap(long id, String expected) {
        MappedAdapter bound = mappedAdapter(id);
        if (expected == null || expected.isBlank() || !expected.equals(bound.map()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "요청 지도와 로봇 지도가 일치하지 않습니다");
        return bound.adapter();
    }

    private final String wafflePiHost;
    private final String simRosbridge;
    private final String simVideo;
    private BiConsumer<Long, RobotAdapter.GoalStatus> goalListener = (id, s) -> {
    };
    private BiConsumer<Long, RobotAdapter.ActuatorStatus> actuatorListener = (id, s) -> {
    };
    interface DetectionListener {
        void accept(long id, String map, String data);
    }

    private DetectionListener detectionListener = (id, map, s) -> {
    };
    private BiConsumer<Long, String> simListener = (id, s) -> {
    };

    public RobotRegistry(RobotRepository repo, @Value("${app.sim-rosbridge-url}") String simRosbridge,
                         @Value("${app.sim-video-url}") String simVideo,
                         @Value("${WAFFLE_PI_HOST:waffle-pi.local}") String wafflePiHost) {
        this.wafflePiHost = wafflePiHost;
        this.repo = repo;
        this.simRosbridge = simRosbridge;
        this.simVideo = simVideo;
    }

    public void setGoalListener(BiConsumer<Long, RobotAdapter.GoalStatus> l) {
        this.goalListener = l;
    }

    public void setActuatorListener(BiConsumer<Long, RobotAdapter.ActuatorStatus> l) {
        this.actuatorListener = l;
    }

    public void setSimListener(BiConsumer<Long, String> l) {
        this.simListener = l;
    }

    public void setDetectionListener(DetectionListener l) {
        this.detectionListener = l;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Order(1)
    public void init() {
        boolean firstStart = repo.robots().isEmpty();
        String physical = om.createObjectNode().put("map", "old_map").put("physical", true).put("rosbridgeUrl", "ws://" + wafflePiHost + ":9090")
                .put("videoUrl", "http://" + wafflePiHost + ":8080").put("imageTransport", "compressed")
                .put("mapRendering", "occupancy").put("launcher", "arduino").toString();
        repo.insertRobotIfMissing("waffle-pi", "Waffle Pi · 실기", "ROSBRIDGE", physical, true);
        String simulation = om.createObjectNode().put("map", "sim").put("physical", false).put("rosbridgeUrl", simRosbridge).put("videoUrl", simVideo)
                .put("imageTransport", "compressed").toString();
        repo.insertRobotIfMissing("tb3-sim", "TurtleBot3 (시뮬레이션)", "ROSBRIDGE", simulation, true);
        if (firstStart) {
            repo.insertRobotIfMissing("mock-1", "가짜 로봇 (ROS 없이 시험)", "MOCK", "{}", false);
        }
        repo.robots().forEach(this::load);
    }

    public synchronized void load(RobotRepository.Robot r) {
        physicalByRobot.remove(r.robotId());
        maps.remove(r.robotId());
        RobotAdapter old = adapters.remove(r.robotId());
        if (old != null) {
            old.close();
        }
        if (!r.enabled()) {
            return;
        }
        try {
            var config = om.readTree(r.config());
            RobotAdapter a = switch (r.adapterType()) {
                case "ROSBRIDGE" -> new RosbridgeRobotAdapter(r.code(), config);
                case "MOCK" -> new MockRobotAdapter(r.code());
                default -> throw new IllegalArgumentException("unknown adapter " + r.adapterType());
            };
            a.onGoalStatus(s -> goalListener.accept(r.robotId(), s));
            a.onActuatorStatus(s -> actuatorListener.accept(r.robotId(), s));
            String map = config.path("map").textValue();
            var physical = config.path("physical");
            a.onDetection(s -> detectionListener.accept(r.robotId(), map, s));
            a.onSimStatus(s -> simListener.accept(r.robotId(), s));
            a.start();
            if (map != null) maps.put(r.robotId(), map);
            adapters.put(r.robotId(), a);
            if (physical.isBoolean()) physicalByRobot.put(r.robotId(), physical.booleanValue());
        } catch (Exception e) {
            log.warn("로봇 {} 어댑터 생성 실패: {}", r.code(), e.toString());
        }
    }

    public RobotAdapter adapter(long robotId) {
        RobotAdapter a = adapters.get(robotId);
        if (a == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "로봇이 비활성 상태이거나 없습니다");
        }
        return a;
    }

    public RobotAdapter adapterOrNull(long robotId) {
        return adapters.get(robotId);
    }

    @PreDestroy
    public void shutdown() {
        adapters.values().forEach(RobotAdapter::close);
    }
}
