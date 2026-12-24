-- 통합 웹(robotdb)에 JetBot Nano 를 같은 지도의 순찰 로봇으로 넣는다. 이미 있으면 건너뛴다.
-- :laptop 은 patrol_bridge.sh 를 켠 노트북 IP(rosbridge :9090, 영상 :8081). 서버와 노트북이 같은 컴퓨터면 host.docker.internal.
-- 실행: docker exec -i <db 컨테이너> psql -U postgres -d robotdb -v ON_ERROR_STOP=1 -v laptop=<노트북 IP> < 02_nano_robot.sql
BEGIN;
INSERT INTO robot (code, name, adapter_type, config, enabled)
SELECT 'jetbot-nano', 'JetBot Mini (Nano) · 실기', 'ROSBRIDGE',
       jsonb_build_object(
           'map', 'old_map', 'kind', 'PATROL', 'physical', true,
           'topics', jsonb_build_object('image', '/stereo/left/image_raw', 'camera', '/stereo/left/camera_info'),
           'videoUrl', 'http://' || :'laptop' || ':8081',
           'rosbridgeUrl', 'ws://' || :'laptop' || ':9090',
           'mapRendering', 'occupancy', 'imageTransport', 'compressed',
           'keepoutForOthers', true),
       true
WHERE NOT EXISTS (SELECT 1 FROM robot WHERE code = 'jetbot-nano');
SELECT robot_id, code, enabled, config->>'rosbridgeUrl' AS rosbridge FROM robot WHERE code = 'jetbot-nano';
COMMIT;
