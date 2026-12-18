-- 투척 보정(관리자 "투척 보정" 탭): 한 번 쏠 때마다 한 줄. 쏜 자리 · 앞 거리 · 쏜 뒤 사진과
-- 사람이 사진에 찍은 목표점 · 맞은 점(사진 가로 · 세로에 대한 0~1 비율), 결과 버튼을 남겨 사거리와 좌우 보정을 정한다.
CREATE TABLE launch_shot (
    shot_id     bigserial     PRIMARY KEY,
    robot_id    bigint        NOT NULL REFERENCES robot (robot_id),
    command_id  varchar(60)   NOT NULL UNIQUE,      -- actuator_command 의 명령 번호
    login       varchar(64)   NOT NULL,
    state       varchar(10)   NOT NULL,              -- SENT DONE FAILED
    fail_reason text,
    map         varchar(64),
    x           double precision,                    -- 쏜 자리(지도 좌표, m)
    y           double precision,
    yaw_deg     double precision,
    front_m     double precision,                    -- 라이다 정면 최소 거리(m) = 앞 목표까지 거리
    photo       bytea,                               -- 쏜 뒤 카메라 사진(JPEG)
    target_x    real,                                -- 목표점(사진 비율 0~1)
    target_y    real,
    hit_x       real,                                -- 맞은 점(사진 비율 0~1)
    hit_y       real,
    result      varchar(10),                         -- HIT SHORT LONG LEFT RIGHT UNSEEN
    note        text,
    created_at  timestamptz   NOT NULL DEFAULT now(),
    updated_at  timestamptz   NOT NULL DEFAULT now()
);
CREATE INDEX launch_shot_robot ON launch_shot (robot_id, shot_id DESC);

-- 실물 Waffle Pi 는 모의 기구 대신 아두이노 투척 기구를 쓴다(Pi 런치 기본값 launcher:=arduino 와 맞춘다).
UPDATE robot SET config = jsonb_set(config, '{launcher}', '"arduino"')
WHERE code = 'waffle-pi' AND coalesce(config->>'launcher', 'mock') = 'mock';
