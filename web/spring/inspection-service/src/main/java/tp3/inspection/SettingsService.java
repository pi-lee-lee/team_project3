package tp3.inspection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 설정: 값이 정해지지 않은 항목(투척 사거리, 열화상 기준 등)을 코드가 아니라 여기서 받는다.
 * 표(app_setting)에 없는 키는 아래 기본값을 쓴다. 키 목록과 뜻은 docs/design/INTERFACES.md 8장.
 */
@Service
public class SettingsService {

    /** 키 → 기본값(JSON 글자). 여기 없는 키는 저장할 수 없다. */
    private static final Map<String, String> DEFAULTS = new LinkedHashMap<>();

    static {
        DEFAULTS.put("launch.mode", "\"APPROVAL\"");            // APPROVAL(사람 승인) | AUTO(자동 투척)
        DEFAULTS.put("launch.range_m", "1.0");                  // 투척 사거리
        DEFAULTS.put("launch.range_tolerance_m", "0.2");
        DEFAULTS.put("launch.aim_tolerance_deg", "8");          // 대상이 정면에서 이 각도 안에 있어야 자동 투척
        DEFAULTS.put("launch.offset_lateral_m", "0");           // 투척 기구가 카메라에서 왼쪽으로 떨어진 거리(m, 오른쪽이면 -). 조준할 때 기구가 대상을 향하게 그만큼 더 돈다
        DEFAULTS.put("launch.count", "1");
        DEFAULTS.put("launch.params", "{}");                    // 기구가 받는 추가 값(세기 등)의 자리
        DEFAULTS.put("launch.search_steps", "3");               // 도착 후 재판독을 다시 해 보는 횟수
        DEFAULTS.put("launch.approval_remind_sec", "30");
        DEFAULTS.put("incident.responder_robot_id", "null");    // 화재·열원 확인은 같은 지도의 투척 기구가 있는 로봇만 사용. 비우면 한가한 로봇 우선, 지정하면 대체하지 않음
        DEFAULTS.put("incident.merge_radius_m", "1.0");         // 이 거리 안의 감지는 열린 사건 하나로 묶는다
        DEFAULTS.put("incident.reopen_grace_sec", "60");     // 사건을 닫은 뒤 이 시간이 지나도 같은 감지가 계속 오면 새 사건으로 다시 연다
        DEFAULTS.put("incident.monitor_interval_sec", "10"); // 투척 뒤 열원이 남았을 때 현장에서 다시 찍어 보는 간격
        DEFAULTS.put("incident.monitor_clear_count", "2");   // 연속으로 이만큼 정상이면 열원이 사라진 것으로 보고 닫는다
        // 열화상 판독(순찰 감시 · 열원 확인 · 화재 재판독): 시연 열화상 사진(무지개 색표, 15~300°C 로그 눈금)에 맞춘 값.
        // 80°C 이상을 뜨거운 곳으로 보고, 그 넓이가 사진 판의 0.2% 이상이면 경고(과열), 3% 이상이면 비상(화재)
        DEFAULTS.put("detect.thermal", """
                {"params": {"palette": "rainbow", "tempMin": 15, "tempMax": 300, "tempScale": "log", "hotC": 80},
                 "grading": {"type": "ranges", "ranges": [{"max": 0.002, "grade": "NORMAL"},
                             {"min": 0.002, "max": 0.03, "grade": "WARNING"}], "default": "EMERGENCY"}}""");
        DEFAULTS.put("patrol.watch", "true");                   // 순찰(점검) 중 1.5초마다 카메라 사진을 열화상 판독(PatrolWatchService)
        DEFAULTS.put("patrol.watch_min_width", "0.08");         // 열화상 판이 사진 가로의 이 비율보다 작게 보이면 판단하지 않는다(옆 벽의 판은 작게 비스듬히 보인다 — 6%로 보인 사진도 등급은 맞게 읽었다)
        DEFAULTS.put("patrol.watch_confirm", "2");              // 같은 등급이 연속 이만큼 나와야 감지로 본다
        DEFAULTS.put("patrol.resume", "true");                  // 화재 · 열원 확인으로 멈춘 순찰을 사건이 끝나면 남은 지점부터 이어서
        DEFAULTS.put("heat.check_distance_m", "1.0");           // 열원(경고)을 보면 이 거리 앞에 가서 확인한다
        DEFAULTS.put("heat.check_looks", "3");                  // 열원 앞에서 몇 번 찍어 볼지(2초 간격 → 3번이면 약 4~6초)
        DEFAULTS.put("camera.hfov_deg", "62.2");                // 로봇 카메라 수평 화각(조준 각 계산)
        DEFAULTS.put("display.control_direction", "false");     // 지도(관제 · 대시보드)에 제어기 방향(주황 실선)을 그릴지. 기본은 숨김
    }

    private final JdbcClient jdbc;
    private final ObjectMapper om = new ObjectMapper();

    public SettingsService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, JsonNode> all() {
        Map<String, JsonNode> m = new LinkedHashMap<>();
        DEFAULTS.forEach((k, v) -> m.put(k, parse(v)));
        jdbc.sql("SELECT key, value::text AS value FROM app_setting").query().listOfRows()
                .forEach(r -> {
                    if (DEFAULTS.containsKey(String.valueOf(r.get("key")))) {
                        m.put(String.valueOf(r.get("key")), parse(String.valueOf(r.get("value"))));
                    }
                });
        return m;
    }

    public JsonNode get(String key) {
        String v = jdbc.sql("SELECT value::text FROM app_setting WHERE key = ?").param(key).query(String.class)
                .optional().orElse(DEFAULTS.get(key));
        return parse(v == null ? "null" : v);
    }

    public String text(String key) {
        return get(key).asText();
    }

    public double number(String key) {
        return get(key).asDouble();
    }

    public int integer(String key) {
        return get(key).asInt();
    }

    public void put(String key, JsonNode value, String by) {
        if (!DEFAULTS.containsKey(key)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "없는 설정: " + key);
        }
        if (value == null || value.isMissingNode()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "value 가 필요합니다");
        }
        if ("launch.mode".equals(key) && !Set.of("APPROVAL", "AUTO").contains(value.asText())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "launch.mode 는 APPROVAL 또는 AUTO");
        }
        JsonNode def = parse(DEFAULTS.get(key));
        if (def.isBoolean() && !value.isBoolean()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, key + " 는 true 또는 false 여야 합니다");
        }
        if (def.isNumber() && !value.isNumber()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, key + " 는 숫자여야 합니다");
        }
        if (def.isObject() && !value.isObject()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, key + " 는 객체(JSON)여야 합니다");
        }
        jdbc.sql("""
                        INSERT INTO app_setting (key, value, updated_by) VALUES (?, CAST(? AS jsonb), ?)
                        ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value, updated_by = EXCLUDED.updated_by,
                                                        updated_at = now()""")
                .params(key, value.toString(), by).update();
    }

    private JsonNode parse(String s) {
        try {
            return om.readTree(s);
        } catch (Exception e) {
            return om.nullNode();
        }
    }
}
