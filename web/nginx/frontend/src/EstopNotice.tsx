import type { RobotSummary } from './api/types';
import { ErrorBox, fmtTime, useAction, useApi } from './util';

export function EstopNotice({ robot, reload }: { robot: RobotSummary | null; reload: () => Promise<void> }) {
  const api = useApi();
  const act = useAction();
  if (!robot?.estop) return null;
  const release = () => {
    if (!window.confirm('로봇 주변에 사람이 없는지 확인하세요. 해제하면 기다리던 예약 점검 · 순찰 · 화재 출동이 바로 시작될 수 있습니다.')) return;
    act.run(async () => {
      try { await api.releaseEstop(robot.robotId); } finally { await reload(); }
    });
  };
  return (
    <div className="card">
      <div className="row wrap">
        <b className="bad" role="status">비상 정지 중</b>
        <span>{robot.estop.by} · {fmtTime(robot.estop.at)}</span>
        <button disabled={act.busy || !robot.estop.sent} onClick={release}>비상 정지 해제</button>
      </div>
      {!robot.estop.sent && (
        <div className="bad" role="alert">로봇에 정지 명령을 보내지 못하고 있습니다. 로봇이 계속 움직일 수 있으니 로봇 전원을 끄세요</div>
      )}
      <div className="muted small">정지 중에는 제어권 획득, 이동, 발사를 할 수 없습니다.</div>
      <ErrorBox msg={act.error} />
    </div>
  );
}
