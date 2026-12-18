package tp3.robot;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tp3.common.CurrentUser;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** 관리자 "투척 보정" 탭. /api/admin/** 라 게이트웨이에서 ADMIN 만 들어온다. */
@RestController
public class LaunchTestController {

    private final LaunchTestService shots;

    public LaunchTestController(LaunchTestService shots) {
        this.shots = shots;
    }

    @PostMapping("/api/admin/launch-test/robots/{robotId}/fire")
    public Map<String, Object> fire(@PathVariable long robotId, HttpServletRequest req) {
        return shots.fire(robotId, CurrentUser.from(req));
    }

    @GetMapping("/api/admin/launch-test/robots/{robotId}/shots")
    public List<Map<String, Object>> list(@PathVariable long robotId, @RequestParam(defaultValue = "200") int limit) {
        return shots.list(robotId, limit);
    }

    @GetMapping("/api/admin/launch-test/robots/{robotId}/shots.csv")
    public ResponseEntity<byte[]> csv(@PathVariable long robotId) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"launch_shots_robot" + robotId + ".csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(shots.csv(robotId).getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping("/api/admin/launch-test/shots/{shotId}/photo")
    public ResponseEntity<byte[]> photo(@PathVariable long shotId) {
        byte[] img = shots.photo(shotId);
        if (img == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "사진이 없습니다");
        }
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).body(img);
    }

    @PutMapping("/api/admin/launch-test/shots/{shotId}")
    public Map<String, Object> mark(@PathVariable long shotId, @RequestBody JsonNode body) {
        return shots.mark(shotId, body);
    }

    @DeleteMapping("/api/admin/launch-test/shots/{shotId}")
    public Map<String, Object> delete(@PathVariable long shotId) {
        shots.delete(shotId);
        return Map.of("deleted", true);
    }
}
