-- 해제 전까지 로봇마다 마지막 비상 정지 한 건만 유지한다.
CREATE TABLE robot_estop (
    robot_id   bigint PRIMARY KEY REFERENCES robot (robot_id),
    stopped_by text NOT NULL,
    stopped_at timestamptz NOT NULL
);
