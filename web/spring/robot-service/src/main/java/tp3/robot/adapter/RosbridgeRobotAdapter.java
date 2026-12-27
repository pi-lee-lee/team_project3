package tp3.robot.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * rosbridge(WebSocket JSON) 기반 어댑터. 시뮬레이션과 실제 TurtleBot3 가 같은 구현을 쓰고,
 * 주소와 토픽 이름만 config 로 다르게 준다.
 *
 * config 예:
 * 카메라 영상은 압축 토픽(<image>/compressed, JPEG)으로 받는다(imageTransport: "compressed", 기본값).
 * 관제 화면 영상(openStream)은 web_video_server 가 압축 프레임을 다시 인코딩하지 않고 그대로 전달한다("raw" 로 두면 원본 토픽).
 *   로봇 쪽에서 다시 인코딩하게 하면(type=mjpeg) 보는 사람마다 매 프레임(초당 약 28장)을 Pi 가 압축해 영상 서버가 멈춘다(실물 확인).
 *   실물 Wi-Fi 에서 영상을 가볍게 하려면 카메라가 처음 압축하는 화질을 낮춘다(waffle_pi.launch.py 의 camera_jpeg_quality).
 * 점검 사진(snapshot)은 그 압축 화질과 상관없이 원본 토픽에서 한 장을 SNAPSHOT_QUALITY 로 압축해 받는다(한 장이라 로봇 부담이 거의 없다).
 *
 * {"rosbridgeUrl":"ws://sim:9090","videoUrl":"http://sim:8080","imageTransport":"compressed",
 *  "topics":{"odom":"/odom","scan":"/scan","camera":"/camera/camera_info","image":"/camera/image_raw",
 *            "battery":"/battery_state","teleop":"/cmd_vel_teleop","goal":"/inspection/goal",
 *            "goalCancel":"/inspection/goal_cancel","goalStatus":"/inspection/goal_status"}}
 */
public class RosbridgeRobotAdapter implements RobotAdapter, WebSocket.Listener {

    private static final Logger log = LoggerFactory.getLogger(RosbridgeRobotAdapter.class);
    private static final List<String> DATA_KEYS = List.of("odom", "scan", "camera", "battery", "goalStatus", "bridge");
    private static final long SCAN_MAX_AGE_NANOS = TimeUnit.MILLISECONDS.toNanos(1500);
    private static final Pattern RESPONSE_GOAL_ID = Pattern.compile("[1-9][0-9]*-r[1-9][0-9]*");
    private static final String SIM_STATUS_TOPIC = "/sim/command_status";

    private record ScanClearance(WebSocket source, long receivedAtNanos, double nearestObstacleM) {}

    private final ObjectMapper om = new ObjectMapper();
    private final String code;
    /** 점검 사진의 JPEG 화질(1~100). 관제 영상 화질(카메라의 압축 화질)과 따로 정한다 */
    private static final int SNAPSHOT_QUALITY = 95;

    private final String url;
    private final String videoUrl;
    private final boolean compressed;
    private final boolean renderOccupancy;
    private final boolean physical;
    private final boolean mockLauncher;
    /** 실물 투척 기구("launcher": "arduino"): 기본 기구 토픽으로 명령을 보내고, 화재 출동 목표는 출동 전용 토픽으로 보낸다. */
    private final boolean deviceLauncher;
    private final Map<String, String> topics = new HashMap<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "rosbridge-" + Thread.currentThread().getId());
        t.setDaemon(true);
        return t;
    });
    private final Object sendLock = new Object();
    private final StringBuilder buf = new StringBuilder();
    private final Map<String, Long> lastMsg = new ConcurrentHashMap<>();
    private final List<Consumer<GoalStatus>> goalListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<ActuatorStatus>> actuatorListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<String>> detectionListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<String>> simListeners = new CopyOnWriteArrayList<>();
    private volatile ActuatorState actuatorState;
    private volatile long actuatorStateAt;
    private volatile Grid grid;

    private volatile WebSocket ws;
    private volatile boolean closed;
    private volatile Pose pose;
    private volatile Double battery;
    private volatile Double front;
    private volatile Set<String> topicList;
    private volatile Boolean navReady;
    private volatile Pose mapPose;
    private volatile long mapPoseAt;
    private volatile double[] scanRanges;
    private volatile double scanAngleMin;
    private volatile double scanAngleInc;
    private volatile double scanRangeMin = 0.12;
    private volatile double scanRangeMax = 8.0;   // 라이다가 보내는 range_min·range_max 로 덮어쓴다
    private volatile ScanClearance scanClearance;
    private volatile java.util.List<double[]> plan = java.util.List.of();
    private volatile java.util.List<double[]> scanMap = java.util.List.of();
    private volatile long scanMapAt;
    private volatile long planAt;
    private volatile DrivePlan drivePlan;
    private volatile long drivePlanAt;
    private volatile MapInfo mapInfo;
    private volatile byte[] mapPng;
    private long mapVersion;
    private volatile Boolean localized;

    public RosbridgeRobotAdapter(String code, JsonNode config) {
        this.code = code;
        this.physical = config.path("physical").booleanValue();
        this.mockLauncher = "mock".equals(config.path("launcher").textValue());
        this.deviceLauncher = "arduino".equals(config.path("launcher").textValue());
        this.renderOccupancy = "occupancy".equals(config.path("mapRendering").asText());
        this.url = config.path("rosbridgeUrl").asText();
        this.videoUrl = config.path("videoUrl").asText("");
        this.compressed = !"raw".equalsIgnoreCase(config.path("imageTransport").asText("compressed"));
        // 기본 토픽 이름. config 의 "topics" 로 로봇마다 바꿀 수 있다.
        Map<String, String> defaults = new HashMap<>();
        defaults.put("odom", "/odom");
        defaults.put("scan", "/scan");
        defaults.put("camera", "/camera/camera_info");
        defaults.put("image", "/camera/image_raw");
        defaults.put("battery", "/battery_state");
        defaults.put("teleop", "/cmd_vel_teleop");
        defaults.put("goal", "/inspection/goal");
        defaults.put("initialPose", "/initialpose");
        defaults.put("goalCancel", "/inspection/goal_cancel");
        defaults.put("goalStatus", "/inspection/goal_status");
        defaults.put("bridge", "/inspection/bridge_status");
        defaults.put("map", "/inspection/map");       // 로봇 측 브리지가 /map 을 주기적으로 다시 발행
        defaults.put("plan", "/plan");
        defaults.put("mapPose", "/inspection/map_pose");
        defaults.put("actuator", "/inspection/actuator");             // 투척 명령(INTERFACES.md 2.2)
        defaults.put("actuatorStatus", "/inspection/actuator_status");
        defaults.put("actuatorState", "/inspection/actuator_state");
        defaults.put("keepout", "/inspection/keepout");               // 금지구역 목록(목표 브리지가 비용 지도에 넣는다)
        defaults.put("simCommand", "/sim/command");                   // 시뮬레이션 전용: 시연 화면이 시뮬레이션 도구를 실행
        defaults.put("simStatus", SIM_STATUS_TOPIC);
        defaults.put("detection", "/patrol/detection");               // 로봇이 스스로 감지해 보내는 것(2.3)
        defaults.put("drivePlan", "/inspection/drive_plan");   // 제어기의 속도 명령과 예상 호(관제 지도의 "제어기 방향")
        defaults.put("scanMap", "/inspection/scan_map");   // 로봇 측에서 스캔 시각의 TF 로 지도 좌표로 바꾼 라이다 점
        topics.putAll(defaults);
        config.path("topics").fields().forEachRemaining(e -> topics.put(e.getKey(), e.getValue().asText()));
        if (mockLauncher) {
            // 사용자 토픽 설정을 읽은 뒤 덮어써 모의 명령이 실물 기구 토픽을 가리키지 못하게 한다.
            topics.put("mockResponseGoal", "/inspection/mock/response_goal");
            topics.put("actuator", "/inspection/mock/actuator");
            topics.put("actuatorStatus", "/inspection/mock/actuator_status");
            topics.put("actuatorState", "/inspection/mock/actuator_state");
        }
        if (deviceLauncher) {
            topics.put("mockResponseGoal", "/inspection/mock/response_goal");   // 로봇 측 이름은 그대로(출동 목표 전용 경로)
        }
    }

    // ------------------------------------------------------------- 연결
    @Override
    public void start() {
        connect();
        sched.scheduleWithFixedDelay(this::refreshTopicList, 5, 30, TimeUnit.SECONDS);
        // 지도는 처음 한 번만 발행(latched)되므로, 받지 못했으면 다시 구독한다
        sched.scheduleWithFixedDelay(this::resubscribeMapIfMissing, 15, 15, TimeUnit.SECONDS);
    }

    private void connect() {
        if (closed) {
            return;
        }
        http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(3))
                .buildAsync(URI.create(url), this)
                .whenComplete((w, e) -> {
                    if (e != null) {
                        log.debug("[{}] rosbridge connect failed: {}", code, e.toString());
                        reconnectLater();
                    }
                });
    }

    private void reconnectLater() {
        ws = null;
        if (!closed) {
            sched.schedule(this::connect, 2, TimeUnit.SECONDS);
        }
    }

    @Override
    public void onOpen(WebSocket webSocket) {
        this.topicList = null;
        this.ws = webSocket;
        log.info("[{}] rosbridge connected {}", code, url);
        webSocket.request(1);
        sched.execute(this::setup);
    }

    private void setup() {
        try {
            subscribe("odom", "nav_msgs/msg/Odometry", 200);
            subscribe("scan", "sensor_msgs/msg/LaserScan", 500);
            subscribe("camera", "sensor_msgs/msg/CameraInfo", 1000);
            subscribe("battery", "sensor_msgs/msg/BatteryState", 1000);
            subscribe("goalStatus", "std_msgs/msg/String", 0);
            subscribe("bridge", "std_msgs/msg/String", 1000);
            subscribe("mapPose", "geometry_msgs/msg/PoseStamped", 200);
            subscribe("plan", "nav_msgs/msg/Path", 1000);
            subscribe("scanMap", "std_msgs/msg/String", 0);
            subscribe("drivePlan", "std_msgs/msg/String", 0);
            subscribe("map", "nav_msgs/msg/OccupancyGrid", 0);
            subscribe("actuatorStatus", "std_msgs/msg/String", 0);
            subscribe("actuatorState", "std_msgs/msg/String", 0);
            subscribe("detection", "std_msgs/msg/String", 0);
            subscribe("simStatus", "std_msgs/msg/String", 0);
            advertise("simCommand", "std_msgs/msg/String");
            advertise("keepout", "std_msgs/msg/String");
            advertise("actuator", "std_msgs/msg/String");
            advertise("teleop", "geometry_msgs/msg/Twist");
            advertise("goal", "std_msgs/msg/String");
            if (mockLauncher || deviceLauncher) advertise("mockResponseGoal", "std_msgs/msg/String");
            advertise("goalCancel", "std_msgs/msg/String");
            advertise("initialPose", "geometry_msgs/msg/PoseWithCovarianceStamped");
            refreshTopicList();
        } catch (Exception e) {
            log.warn("[{}] setup failed: {}", code, e.toString());
        }
    }

    private void subscribe(String key, String type, int throttleMs) {
        ObjectNode m = om.createObjectNode().put("op", "subscribe").put("topic", topics.get(key)).put("type", type)
                .put("queue_length", 1);
        if (throttleMs > 0) {
            m.put("throttle_rate", throttleMs);
        }
        send(m);
    }

    private void advertise(String key, String type) {
        send(om.createObjectNode().put("op", "advertise").put("topic", topics.get(key)).put("type", type));
    }

    private void resubscribeMapIfMissing() {
        if (ws != null && mapPng == null) {
            try {
                send(om.createObjectNode().put("op", "unsubscribe").put("topic", topics.get("map")));
                subscribe("map", "nav_msgs/msg/OccupancyGrid", 0);
            } catch (Exception ignored) {
                // 다음 주기에 다시 시도
            }
        }
    }

    private void refreshTopicList() {
        if (ws != null) {
            try {
                send(om.createObjectNode().put("op", "call_service").put("service", "/rosapi/topics")
                        .put("id", "topics"));
            } catch (Exception ignored) {
                // 연결이 끊긴 경우 다음 주기에 다시 시도
            }
        }
    }

    private void send(JsonNode msg) {
        WebSocket w = ws;
        if (w == null) {
            throw new IllegalStateException("rosbridge not connected");
        }
        synchronized (sendLock) {
            try {
                w.sendText(om.writeValueAsString(msg), true).get(3, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException("rosbridge send failed: " + e, e);
            }
        }
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        buf.append(data);
        if (last) {
            String text = buf.toString();
            buf.setLength(0);
            try {
                handle(webSocket, om.readTree(text));
            } catch (Exception e) {
                log.debug("[{}] bad message: {}", code, e.toString());
            }
        }
        webSocket.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        log.info("[{}] rosbridge closed {}", code, statusCode);
        reconnectLater();
        return null;
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        log.info("[{}] rosbridge error {}", code, error.toString());
        reconnectLater();
    }

    // ------------------------------------------------------------- 수신 처리
    private void handle(WebSocket source, JsonNode n) {
        String op = n.path("op").asText();
        if ("service_response".equals(op) && "topics".equals(n.path("id").asText())) {
            JsonNode names = n.path("values").path("topics");
            if (!names.isArray()) return;
            Set<String> s = ConcurrentHashMap.newKeySet();
            names.forEach(t -> s.add(t.asText()));
            topicList = s;
            return;
        }
        if (!"publish".equals(op)) {
            return;
        }
        String topic = n.path("topic").asText();
        JsonNode msg = n.path("msg");
        if (topic.equals(topics.get("map"))) {
            onMap(msg);
            return;
        }
        if (topic.equals(topics.get("actuatorStatus"))) {
            try {
                JsonNode s = om.readTree(msg.path("data").asText());
                ActuatorStatus st = new ActuatorStatus(s.path("commandId").asText(), s.path("state").asText(),
                        s.path("code").asText(""), s.path("reason").asText(""), s.path("launched").asInt(0));
                actuatorListeners.forEach(l -> l.accept(st));
            } catch (Exception e) {
                log.debug("[{}] bad actuator status", code);
            }
            return;
        }
        if (topic.equals(topics.get("actuatorState"))) {
            try {
                JsonNode s = om.readTree(msg.path("data").asText());
                // 잘못된 메시지로 기구가 있다고 판단하거나 마지막 수신 시각을 갱신하지 않는다.
                if (s == null || !s.path("ready").isBoolean()) return;
                JsonNode remaining = s.path("remaining");
                if (s.hasNonNull("remaining") && (!remaining.isIntegralNumber() || !remaining.canConvertToInt())) return;
                if (s.has("fault") && !s.path("fault").isTextual()) return;
                actuatorState = new ActuatorState(s.path("ready").booleanValue(),
                        s.hasNonNull("remaining") ? remaining.intValue() : null, s.path("fault").asText(""));
                actuatorStateAt = System.currentTimeMillis();
            } catch (Exception e) {
                log.debug("[{}] bad actuator state", code);
            }
            return;
        }
        if (topic.equals(topics.get("simStatus"))) {
            String data = msg.path("data").asText();
            simListeners.forEach(l -> l.accept(data));
            return;
        }
        if (topic.equals(topics.get("detection"))) {
            String data = msg.path("data").asText();
            detectionListeners.forEach(l -> l.accept(data));
            return;
        }
        if (topic.equals(topics.get("mapPose"))) {
            JsonNode p = msg.path("pose");
            mapPose = new Pose(p.path("position").path("x").asDouble(), p.path("position").path("y").asDouble(),
                    yawOf(p.path("orientation")));
            mapPoseAt = System.currentTimeMillis();
            return;
        }
        if (topic.equals(topics.get("scanMap"))) {
            try {
                JsonNode pts = om.readTree(msg.path("data").asText()).path("pts");
                java.util.List<double[]> list = new java.util.ArrayList<>(pts.size());
                pts.forEach(p -> list.add(new double[]{p.get(0).asDouble(), p.get(1).asDouble()}));
                scanMap = list;
                scanMapAt = System.currentTimeMillis();
            } catch (Exception e) {
                log.debug("[{}] bad scan_map", code);
            }
            return;
        }
        if (topic.equals(topics.get("drivePlan"))) {
            try {
                JsonNode d = om.readTree(msg.path("data").asText());
                java.util.List<double[]> list = new java.util.ArrayList<>();
                d.path("traj").forEach(p -> list.add(new double[]{p.get(0).asDouble(), p.get(1).asDouble()}));
                drivePlan = new DrivePlan(d.path("v").asDouble(), d.path("w").asDouble(), list);
                drivePlanAt = System.currentTimeMillis();
            } catch (Exception e) {
                log.debug("[{}] bad drive_plan", code);
            }
            return;
        }
        if (topic.equals(topics.get("plan"))) {
            java.util.List<double[]> pts = new java.util.ArrayList<>();
            JsonNode poses = msg.path("poses");
            int step = Math.max(1, poses.size() / 300);
            for (int i = 0; i < poses.size(); i += step) {
                JsonNode q = poses.get(i).path("pose").path("position");
                pts.add(new double[]{q.path("x").asDouble(), q.path("y").asDouble()});
            }
            plan = pts;
            planAt = System.currentTimeMillis();
            return;
        }
        String key = topics.entrySet().stream().filter(e -> e.getValue().equals(topic)).map(Map.Entry::getKey)
                .filter(DATA_KEYS::contains).findFirst().orElse(null);
        if (key == null) {
            return;
        }
        lastMsg.put(key, System.currentTimeMillis());
        switch (key) {
            case "odom" -> {
                JsonNode p = msg.path("pose").path("pose");
                JsonNode q = p.path("orientation");
                double yaw = Math.atan2(2 * (q.path("w").asDouble() * q.path("z").asDouble()
                                + q.path("x").asDouble() * q.path("y").asDouble()),
                        1 - 2 * (Math.pow(q.path("y").asDouble(), 2) + Math.pow(q.path("z").asDouble(), 2)));
                pose = new Pose(p.path("position").path("x").asDouble(), p.path("position").path("y").asDouble(), yaw);
            }
            case "scan" -> {
                long receivedAtNanos = System.nanoTime();
                front = frontMin(msg);
                JsonNode rs = msg.path("ranges");
                double rangeMin = msg.path("range_min").asDouble(Double.NaN);
                double rangeMax = msg.path("range_max").asDouble(Double.NaN);
                double nearest = Double.POSITIVE_INFINITY;
                double[] arr = new double[rs.size()];
                for (int i = 0; i < arr.length; i++) {
                    JsonNode r = rs.get(i);
                    double distance = r == null || !r.isNumber() ? Double.NaN : r.asDouble();
                    arr[i] = distance;
                    if (Double.isFinite(distance) && rangeMin < distance && distance < rangeMax) {
                        nearest = Math.min(nearest, distance);
                    }
                }
                scanAngleMin = msg.path("angle_min").asDouble();
                scanAngleInc = msg.path("angle_increment").asDouble();
                scanRangeMin = msg.path("range_min").asDouble(scanRangeMin);
                scanRangeMax = msg.path("range_max").asDouble(scanRangeMax);
                scanRanges = arr;
                scanClearance = rs.isArray() && Double.isFinite(rangeMin) && Double.isFinite(rangeMax) && rangeMin < rangeMax
                        ? new ScanClearance(source, receivedAtNanos, nearest) : null;
            }
            case "battery" -> {
                double pct = msg.path("percentage").asDouble(Double.NaN);
                battery = Double.isNaN(pct) ? null : (pct <= 1.0 ? pct * 100 : pct);
            }
            case "goalStatus" -> {
                try {
                    JsonNode s = om.readTree(msg.path("data").asText());
                    GoalStatus gs = new GoalStatus(s.path("goalId").asText(), s.path("state").asText(),
                            s.path("reason").asText(""), s.path("code").asText(""), s.path("detoured").asBoolean(false),
                            s.path("recoveries").asInt(0));
                    goalListeners.forEach(l -> l.accept(gs));
                } catch (Exception e) {
                    log.debug("[{}] bad goal status", code);
                }
            }
            case "bridge" -> {
                try {
                    JsonNode s = om.readTree(msg.path("data").asText());
                    navReady = s.path("navReady").asBoolean(false);
                    localized = s.path("localized").asBoolean(false);
                } catch (Exception e) {
                    log.debug("[{}] bad bridge status", code);
                }
            }
            default -> {
            }
        }
    }

    private static double yawOf(JsonNode q) {
        return Math.atan2(2 * (q.path("w").asDouble() * q.path("z").asDouble() + q.path("x").asDouble() * q.path("y").asDouble()),
                1 - 2 * (Math.pow(q.path("y").asDouble(), 2) + Math.pow(q.path("z").asDouble(), 2)));
    }

    /** OccupancyGrid → 다듬은 지도 그림(MapRenderer). 이미지 위쪽이 지도의 +y. */
    private void onMap(JsonNode msg) {
        try {
            JsonNode info = msg.path("info");
            int w = info.path("width").asInt();
            int h = info.path("height").asInt();
            JsonNode data = msg.path("data");
            if (w <= 0 || h <= 0 || data.size() < w * h) {
                return;
            }
            int[] cells = new int[w * h];
            for (int i = 0; i < cells.length; i++) {
                cells[i] = data.get(i).asInt();
            }
            double res = info.path("resolution").asDouble(0.05);
            JsonNode o = info.path("origin").path("position");
            // 다듬어 둔 그림이 있는 지도(old_map)는 그 그림과 잘라 낸 범위로 보여 준다
            DrawnMaps.Drawn drawn = DrawnMaps.find(w, h, res, o.path("x").asDouble(), o.path("y").asDouble());
            byte[] png = drawn != null ? drawn.png()
                    : renderOccupancy ? MapRenderer.renderOccupancy(w, h, cells) : MapRenderer.render(w, h, res, cells);
            synchronized (this) {
                grid = new Grid(w, h, res, o.path("x").asDouble(), o.path("y").asDouble(), cells);
                mapVersion++;
                mapPng = png;
                mapInfo = drawn != null
                        ? new MapInfo(drawn.width(), drawn.height(), res, drawn.originX(), drawn.originY(), mapVersion)
                        : new MapInfo(w, h, res, o.path("x").asDouble(), o.path("y").asDouble(), mapVersion);
            }
        } catch (Exception e) {
            log.debug("[{}] bad map: {}", code, e.toString());
        }
    }

    @Override
    public Grid grid() {
        return grid;
    }

    @Override
    public void actuate(String commandId, String kind, int count, String paramsJson) {
        if (!actuatorAllowed()) {
            throw new UnsupportedOperationException("로봇 연결 설정의 투척 기구(launcher) 또는 기구 상태 수신 여부를 확인하세요");
        }
        ObjectNode data = om.createObjectNode().put("commandId", commandId).put("kind", kind).put("count", count);
        try {
            data.set("params", om.readTree(paramsJson == null ? "{}" : paramsJson));
        } catch (Exception e) {
            data.putObject("params");
        }
        publishString("actuator", data.toString());
    }

    @Override
    public void onActuatorStatus(Consumer<ActuatorStatus> listener) {
        actuatorListeners.add(listener);
    }

    /** 3초 안에 상태를 받았을 때만 돌려준다(기구가 없거나 응답이 끊기면 null). */
    @Override
    public ActuatorState actuatorState() {
        return actuatorAllowed() && System.currentTimeMillis() - actuatorStateAt < 3000 ? actuatorState : null;
    }

    @Override
    public Boolean hasLauncher() {
        if (mockLauncher || deviceLauncher) return true;
        if (physical) return false;
        // 구독만 해도 토픽 목록에 나타난다. 이 어댑터가 받은 마지막 상태는 재연결해도 유지한다.
        return actuatorState == null ? null : Boolean.TRUE;
    }

    /** 실물은 기구 설정이 필수다. 그 외에는 기구 상태를 받은 적이 있어도 허용한다. */
    private boolean actuatorAllowed() {
        return Boolean.TRUE.equals(hasLauncher());
    }

    @Override
    public void keepout(String json) {
        publishString("keepout", json);
    }

    @Override
    public void simCommand(String id, String tool, java.util.List<String> args) {
        ObjectNode data = om.createObjectNode().put("id", id).put("tool", tool);
        var arr = data.putArray("args");
        args.forEach(arr::add);
        publishString("simCommand", data.toString());
    }

    @Override
    public void onSimStatus(Consumer<String> listener) {
        simListeners.add(listener);
    }

    /** 시뮬레이션 명령 노드(sim_control.py)가 떠 있는 로봇인가 — 토픽 목록으로 판단한다. */
    public boolean isSimulation() {
        Set<String> tl = topicList;
        return tl != null && tl.contains(topics.get("simStatus"));
    }

    @Override
    public void onDetection(Consumer<String> listener) {
        detectionListeners.add(listener);
    }

    @Override
    public MapInfo mapInfo() {
        return mapInfo;
    }

    @Override
    public byte[] mapPng() {
        return mapPng;
    }

    @Override
    public MapView mapView() {
        long now = System.currentTimeMillis();
        Pose p = now - mapPoseAt < 3000 ? mapPose : null;
        java.util.List<double[]> scanPts = new java.util.ArrayList<>();
        double[] rs = scanRanges;
        if (now - scanMapAt < 1500) {
            scanPts = scanMap;                 // 로봇 측에서 시각을 맞춰 바꾼 점(정확)
        } else if (p != null && rs != null) {  // 없으면 서버에서 최근 위치로 근사
            for (int i = 0; i < rs.length; i += 2) {
                double r = rs[i];
                if (Double.isNaN(r) || Double.isInfinite(r) || r <= scanRangeMin || r >= scanRangeMax) {
                    continue;
                }
                double a = p.yaw() + scanAngleMin + i * scanAngleInc;
                scanPts.add(new double[]{Math.round((p.x() + r * Math.cos(a)) * 100) / 100.0,
                        Math.round((p.y() + r * Math.sin(a)) * 100) / 100.0});
            }
        }
        // 경로는 처음 한 번만 계획되어 /plan 도 한 번만 온다. 제어기가 명령을 내는 동안(주행 중)에는 계속 보여 주고,
        // 계획도 명령도 3초 넘게 없으면(도착·취소) 지운다. 이미 지나온 부분은 잘라 로봇 앞쪽만 남긴다.
        java.util.List<double[]> path = now - Math.max(planAt, drivePlanAt) < 3000 ? plan : java.util.List.of();
        if (p != null && path.size() > 2) {
            int best = 0;
            double bd = Double.MAX_VALUE;
            for (int i = 0; i < path.size(); i++) {
                double d = Math.hypot(path.get(i)[0] - p.x(), path.get(i)[1] - p.y());
                if (d < bd) {
                    bd = d;
                    best = i;
                }
            }
            path = path.subList(Math.min(best, path.size() - 2), path.size());
        }
        return new MapView(p, scanPts, path, now - drivePlanAt < 600 ? drivePlan : null);
    }

    private static Double frontMin(JsonNode scan) {
        double min = Double.POSITIVE_INFINITY;
        double a0 = scan.path("angle_min").asDouble();
        double inc = scan.path("angle_increment").asDouble();
        double rmin = scan.path("range_min").asDouble();
        double rmax = scan.path("range_max").asDouble();
        JsonNode ranges = scan.path("ranges");
        for (int i = 0; i < ranges.size(); i++) {
            JsonNode r = ranges.get(i);
            if (r == null || r.isNull() || !r.isNumber()) {
                continue;
            }
            double ang = Math.atan2(Math.sin(a0 + i * inc), Math.cos(a0 + i * inc));
            double v = r.asDouble();
            if (Math.abs(ang) <= Math.toRadians(25) && v > rmin && v < rmax) {
                min = Math.min(min, v);
            }
        }
        return Double.isInfinite(min) ? null : min;
    }

    // ------------------------------------------------------------- RobotAdapter
    @Override
    public State state() {
        long now = System.currentTimeMillis();
        Map<String, Long> ages = new LinkedHashMap<>();
        for (String k : DATA_KEYS) {
            Long t = lastMsg.get(k);
            if (!k.equals("goalStatus")) {
                ages.put(k.equals("bridge") ? "nav" : k, t == null ? null : now - t);
            }
        }
        Long b = lastMsg.get("bridge");
        boolean fresh = b != null && now - b < 3000;
        return new State(ws != null, pose, battery, front, ages, fresh ? navReady : (b == null ? null : false),
                fresh ? localized : null);
    }

    @Override
    public Double nearestObstacleM() {
        ScanClearance scan = scanClearance;
        WebSocket connection = ws;
        if (closed || connection == null || connection.isInputClosed() || connection.isOutputClosed()
                || scan == null || scan.source() != connection
                || System.nanoTime() - scan.receivedAtNanos() > SCAN_MAX_AGE_NANOS) {
            return null;
        }
        return scan.nearestObstacleM();
    }

    @Override
    public Double rangeAt(double angleRad, double halfWidthRad) {
        ScanClearance scan = scanClearance;
        double[] rs = scanRanges;
        if (rs == null || scan == null || System.nanoTime() - scan.receivedAtNanos() > SCAN_MAX_AGE_NANOS) {
            return null;
        }
        java.util.List<Double> vals = new java.util.ArrayList<>();
        for (int i = 0; i < rs.length; i++) {
            double r = rs[i];
            if (Double.isNaN(r) || Double.isInfinite(r) || r <= scanRangeMin || r >= scanRangeMax) {
                continue;
            }
            double a = scanAngleMin + i * scanAngleInc;
            double d = Math.atan2(Math.sin(a - angleRad), Math.cos(a - angleRad));
            if (Math.abs(d) <= halfWidthRad) {
                vals.add(r);
            }
        }
        if (vals.isEmpty()) {
            return null;
        }
        java.util.Collections.sort(vals);
        return vals.get(vals.size() / 2);
    }

    @Override
    public Map<String, String> capabilities() {
        Map<String, String> caps = new LinkedHashMap<>();
        long now = System.currentTimeMillis();
        Set<String> tl = topicList;
        for (String k : List.of("odom", "scan", "camera", "battery", "nav")) {
            String topicKey = k.equals("nav") ? "bridge" : k;
            Long t = lastMsg.get(topicKey);
            if (k.equals("camera") && compressed && tl != null && !tl.contains(topics.get("image") + "/compressed")) {
                caps.put(k, "UNSUPPORTED");     // 압축 영상 토픽이 없다(로봇에 compressed_image_transport 필요)
            } else if (k.equals("nav") && t != null && now - t < 5000) {
                caps.put(k, Boolean.TRUE.equals(navReady) ? "VERIFIED" : "STALE");
            } else if (t != null && now - t < 5000) {
                caps.put(k, "VERIFIED");
            } else if (tl == null) {
                caps.put(k, "UNKNOWN");
            } else if (tl.contains(topics.get(topicKey))) {
                caps.put(k, t == null ? "SUPPORTED" : "STALE");
            } else {
                caps.put(k, "UNSUPPORTED");
            }
        }
        // 투척 기구: 상태 토픽을 받고 있으면 있음, 토픽만 있으면 응답 없음, 토픽도 없으면 미지원
        caps.put("launcher", actuatorState() != null ? "VERIFIED"
                : tl == null ? "UNKNOWN" : tl.contains(topics.get("actuatorState")) ? "STALE" : "UNSUPPORTED");
        return caps;
    }

    @Override
    public void sendGoal(String goalId, double x, double y, double yaw) {
        sendGoal(goalId, x, y, yaw, null);
    }

    @Override
    public void sendGoal(String goalId, double x, double y, double yaw, double[] exitZone) {
        // 대응 로봇을 고른 뒤 연결 설정이 바뀌었을 수 있다.
        boolean response = RESPONSE_GOAL_ID.matcher(goalId).matches();
        if (response && !actuatorAllowed()) {
            throw new IllegalStateException("투척 기구가 확인되지 않아 출동 목표를 보내지 않습니다");
        }
        ObjectNode data = om.createObjectNode().put("goalId", goalId).put("x", x).put("y", y).put("yaw", yaw);
        if (exitZone != null && exitZone.length == 4) {
            var z = data.putArray("exitZone");      // 목표 브리지: 이 구역 안에서 막히면 복구 없이 바로 진입 불가
            for (double v : exitZone) {
                z.add(v);
            }
        }
        String topicKey = (mockLauncher || deviceLauncher) && response ? "mockResponseGoal" : "goal";
        publishString(topicKey, data.toString());
    }

    @Override
    public void cancelGoal(String goalId) {
        publishString("goalCancel", om.createObjectNode().put("goalId", goalId).toString());
    }

    private void publishString(String key, String data) {
        send(om.createObjectNode().put("op", "publish").put("topic", topics.get(key))
                .set("msg", om.createObjectNode().put("data", data)));
    }

    @Override
    public void onGoalStatus(Consumer<GoalStatus> listener) {
        goalListeners.add(listener);
    }

    @Override
    public void teleop(double linear, double angular) {
        ObjectNode msg = om.createObjectNode();
        msg.putObject("linear").put("x", linear).put("y", 0.0).put("z", 0.0);
        msg.putObject("angular").put("x", 0.0).put("y", 0.0).put("z", angular);
        send(om.createObjectNode().put("op", "publish").put("topic", topics.get("teleop")).set("msg", msg));
    }

    /**
     * /initialpose 발행. 분산은 rviz '2D Pose Estimate' 와 같다(위치 0.25, 방향 0.0685 ≈ ±15°) — 조금 어긋나게 찍어도
     * 로봇이 움직이며 라이다로 맞춰 간다. 시각은 0: AMCL 은 그 시각의 odom 변환을 못 찾으면 지금 위치로 본다.
     */
    @Override
    public void setInitialPose(double x, double y, double yaw) {
        ObjectNode msg = om.createObjectNode();
        ObjectNode header = msg.putObject("header");
        header.putObject("stamp").put("sec", 0).put("nanosec", 0);
        header.put("frame_id", "map");
        ObjectNode pose = msg.putObject("pose");
        ObjectNode p = pose.putObject("pose");
        p.putObject("position").put("x", x).put("y", y).put("z", 0.0);
        p.putObject("orientation").put("x", 0.0).put("y", 0.0).put("z", Math.sin(yaw / 2)).put("w", Math.cos(yaw / 2));
        var cov = pose.putArray("covariance");
        for (int i = 0; i < 36; i++) {
            cov.add(i == 0 || i == 7 ? 0.25 : i == 35 ? 0.06853891945200942 : 0.0);
        }
        send(om.createObjectNode().put("op", "publish").put("topic", topics.get("initialPose")).set("msg", msg));
    }

    @Override
    public void stop() {
        try {
            cancelGoal("*");
        } finally {
            teleop(0, 0);
        }
    }

    @Override
    public byte[] snapshot() throws IOException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(videoUrl + "/snapshot?topic=" + enc(topics.get("image")) + "&type=jpeg&quality=" + SNAPSHOT_QUALITY))
                .timeout(Duration.ofSeconds(5)).build();
        try {
            HttpResponse<byte[]> res = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() != 200 || res.body().length < 100) {
                throw new IOException("snapshot HTTP " + res.statusCode());
            }
            return res.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    @Override
    public MjpegStream openStream() throws IOException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(videoUrl + "/stream?type=" + (compressed ? "ros_compressed" : "mjpeg&quality=60") + "&topic="
                + enc(topics.get("image")))).build();
        try {
            HttpResponse<InputStream> res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (res.statusCode() != 200) {
                res.body().close();
                throw new IOException("stream HTTP " + res.statusCode());
            }
            return new MjpegStream(res.headers().firstValue("Content-Type")
                    .orElse("multipart/x-mixed-replace;boundary=boundarydonotcross"), res.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    /** web_video_server 는 토픽 이름을 URL 디코딩하지 않으므로 그대로 넣는다(ROS 토픽 이름은 '/', 영숫자, '_' 만 허용). */
    private static String enc(String s) {
        if (!s.matches("[A-Za-z0-9_/~]+")) {
            throw new IllegalArgumentException("invalid topic name: " + s);
        }
        return s;
    }

    @Override
    public void close() {
        closed = true;
        WebSocket w = ws;
        if (w != null) {
            w.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
        }
        sched.shutdownNow();
    }
}
