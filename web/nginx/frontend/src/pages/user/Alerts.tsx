import { useState } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import type { AlertRow, DashAlert } from '../../api/types';
import { ErrorBox, REASON_LABEL, ago, fmtTime, useAction, useApi, usePoll } from '../../util';
import { Empty, Group, Meta, MetaLine, Page, PointBadge, Segmented, Tag } from '../../ui';
import { Icon } from '../../Icon';
import './user.css';

/**
 * 묶음(대시보드 '경고' 칸과 같다):
 * - field  경고: 현장에 문제가 있다(경고 표 — 확인 · 해제를 남긴다) + 사람 판정 '이상'
 * - check  재확인: 현장이 괜찮은지 아직 모른다(재촬영 후보 · 확인 불가, 지점마다 최근 것 한 줄). [다시 점검]으로 그 지점만 다시 찍는다
 * - system 로봇·서버 문제: 로봇 연결 끊김 · 작업 실패 · 중단
 * 재확인 · 로봇·서버는 경고 표에 저장하지 않고 그때그때 계산한다 — 확인 · 해제가 없고, 풀리면 목록에서 사라진다.
 */
type Tab = 'field' | 'check' | 'system';
type Filter = 'open' | 'resolved';
const FILTERS: [Filter, string][] = [['open', '열린 경고'], ['resolved', '해제된 경고']];
const TYPE: Record<string, [string, string]> = {
  RULE_VIOLATION: ['규칙 위반', 'ruler'], EXIT_BLOCKED: ['비상구 앞 통로 막힘', 'door.left.hand.open'], FIRE_DETECTED: ['화재 감지', 'flame.fill'], HEAT_WARNING: ['열원 감지', 'flame.fill'],
  DETECTION_NO_MAP: ['지도 없는 로봇의 감지', 'flame.fill'],
};
const DERIVED: Record<string, [string, string]> = {
  OBS_ABNORMAL: ['이상 판정', 'exclamationmark.triangle.fill'], OBS_RETAKE: ['재촬영 후보', 'photo'], OBS_UNABLE: ['확인 불가', 'nosign'],
  TASK_FAILED: ['작업 실패', 'xmark.circle.fill'], TASK_INTERRUPTED: ['작업 중단(상태 불명)', 'exclamationmark.triangle.fill'],
};

/** 경고가 가리키는 대상의 화면 주소. 없으면 null */
export function alertLink(a: Pick<AlertRow, 'ref_kind' | 'ref_id' | 'task_id'>) {
  if (a.ref_kind === 'incident') return `/app/incidents/${a.ref_id}`;
  if (a.ref_kind === 'observation' && a.task_id) return `/app/tasks/${a.task_id}/observations/${a.ref_id}`;
  if (a.ref_kind === 'task') return `/app/tasks/${a.ref_id}`;
  if (a.task_id) return `/app/tasks/${a.task_id}`;
  return null;
}

/** U6 경고: 경고 · 재확인 · 로봇·서버 세 탭. */
export default function Alerts() {
  const api = useApi();
  const navigate = useNavigate();
  const [tab, setTab] = useState<Tab>('field');
  const [filter, setFilter] = useState<Filter>('open');
  const stored = usePoll(() => api.alerts(filter === 'open' ? 'OPEN,ACKED' : 'RESOLVED'), 3000, [filter]);
  const openStored = usePoll(() => api.alerts('OPEN,ACKED'), 3000);   // 탭 건수용(해제된 경고를 볼 때도 열린 건수를 보인다)
  const overview = usePoll(() => api.dashboard(), 5000);
  const robots = usePoll(() => api.robots(), 5000);
  const act = useAction();
  const run = (fn: () => Promise<unknown>) => { if (!act.busy) act.run(async () => { await fn(); await stored.reload(); await openStored.reload(); }); };
  const recheck = (obsId: number) => {
    if (!act.busy) act.run(async () => navigate(`/app/tasks/${(await api.recheck(obsId)).task_id}`));
  };

  const derived = overview.data?.alerts.filter((a) => !a.alert_id && DERIVED[a.type]) ?? [];
  const abnormal = derived.filter((a) => a.type === 'OBS_ABNORMAL');
  const check = derived.filter((a) => a.type === 'OBS_RETAKE' || a.type === 'OBS_UNABLE');
  const tasks = derived.filter((a) => a.type.startsWith('TASK_'));
  const down = (robots.data ?? []).filter((r) => r.enabled && !r.connected);
  const count = { field: (openStored.data?.length ?? 0) + abnormal.length, check: check.length, system: down.length + tasks.length };
  const TABS: [Tab, string][] = [['field', `경고 ${count.field}`], ['check', `재확인 ${count.check}`], ['system', `로봇·서버 ${count.system}`]];

  return (
    <Page title="경고">
      <Segmented value={tab} options={TABS} onChange={setTab} full />
      <ErrorBox msg={act.error || stored.error || overview.error} />

      {tab === 'field' && <>
        <Segmented value={filter} options={FILTERS} onChange={setFilter} full />
        {stored.data && stored.data.length === 0 && (filter === 'resolved' || !abnormal.length) ? (
          <Empty icon={filter === 'open' ? 'checkmark.circle.fill' : 'tray'} title={filter === 'open' ? '열린 경고가 없습니다' : '해제된 경고가 없습니다'} />
        ) : stored.data && (
          <Group>
            {stored.data.map((a) => <StoredRow key={a.alert_id} a={a} busy={act.busy}
              onAck={() => run(() => api.ackAlert(a.alert_id))}
              onResolve={() => { if (window.confirm('이 경고를 해제할까요?')) run(() => api.resolveAlert(a.alert_id)); }} />)}
            {filter === 'open' && abnormal.map((a) => <DerivedRow key={`${a.type}-${a.ref_id}`} a={a} tone="var(--orange)" />)}
          </Group>
        )}
      </>}

      {tab === 'check' && (check.length === 0 ? (
        <Empty icon="checkmark.circle.fill" title="다시 확인할 지점이 없습니다" />
      ) : (
        <Group>
          {check.map((a) => (
            <DerivedRow key={`${a.type}-${a.ref_id}`} a={a} tone="var(--blue)">
              {a.ref_id && <button type="button" disabled={act.busy} title="이 지점만 다시 점검하는 작업을 요청합니다"
                onClick={() => recheck(a.ref_id!)}>다시 점검</button>}
            </DerivedRow>
          ))}
        </Group>
      ))}

      {tab === 'system' && (count.system === 0 ? (
        <Empty icon="checkmark.circle.fill" title="로봇·서버 문제가 없습니다" />
      ) : (
        <Group>
          {down.map((r) => (
            <Link key={`robot-${r.robotId}`} to="/app/monitor" className="cell rich">
              <span className="cell-icon" style={{ background: 'var(--red)' }}><Icon name="wifi.slash" size={18} /></span>
              <span className="cell-main">
                <span className="cell-title">{r.code} 연결 끊김<Tag tone="red">로봇</Tag></span>
                <span className="cell-sub"><MetaLine><Meta icon="cpu">{r.name}</Meta><Meta icon="clock">지금</Meta></MetaLine></span>
              </span>
            </Link>
          ))}
          {tasks.map((a) => <DerivedRow key={`${a.type}-${a.ref_id}`} a={a} tone="var(--red)" />)}
        </Group>
      ))}
    </Page>
  );
}

/** 경고 표에 있는 경고 한 줄(확인 · 해제) */
function StoredRow({ a, busy, onAck, onResolve }: { a: AlertRow; busy: boolean; onAck: () => void; onResolve: () => void }) {
  const to = alertLink(a);
  const [typeLabel, icon] = TYPE[a.type] ?? [a.type, 'exclamationmark.triangle.fill'];
  const emergency = a.grade === 'EMERGENCY';
  return (
    <div className="cell rich">
      <span className="cell-icon" style={{ background: a.state === 'RESOLVED' ? '#8e8e93' : emergency ? 'var(--red)' : 'var(--orange)' }}>
        <Icon name={icon} size={18} /></span>
      <span className="cell-main">
        <span className="cell-title">
          {to ? <Link to={to}>{a.title}</Link> : a.title}
          <Tag tone={emergency ? 'red' : 'orange'}>{emergency ? '비상' : '경고'}</Tag>
          {a.state === 'ACKED' && <Tag tone="blue" icon="checkmark">확인함</Tag>}
          {a.state === 'RESOLVED' && <Tag tone="gray">해제</Tag>}
        </span>
        <span className="cell-sub">
          {a.detail && <MetaLine><span className="meta-text">{a.detail}</span></MetaLine>}
          <MetaLine>
            {a.point_code && <PointBadge code={a.point_code} name={a.point_name ?? undefined} />}
            <Meta icon="ruler">{typeLabel}</Meta>
            <Meta icon="clock">{fmtTime(a.opened_at)} ({ago(a.opened_at)})</Meta>
            {a.acked_by && <Meta icon="person.crop.circle">확인 {a.acked_by}</Meta>}
            {a.resolved_by && <Meta icon="checkmark.circle.fill">해제 {a.resolved_by === 'SYSTEM' ? '자동' : a.resolved_by} · {fmtTime(a.resolved_at)}</Meta>}
          </MetaLine>
          {a.comment && <span className="note-line">{a.comment}</span>}
        </span>
      </span>
      {a.state !== 'RESOLVED' && (
        <span className="cell-actions">
          {a.state === 'OPEN' && <button type="button" disabled={busy} onClick={onAck}>확인</button>}
          <button type="button" disabled={busy} title="1 관리자 · 2 매니저만 할 수 있습니다" onClick={onResolve}>해제</button>
        </span>
      )}
    </div>
  );
}

/** 그때그때 계산한 항목 한 줄(재촬영 후보 · 확인 불가 · 이상 판정 · 작업 실패). 확인 · 해제 없음 */
function DerivedRow({ a, tone, children }: { a: DashAlert; tone: string; children?: React.ReactNode }) {
  const [label, icon] = DERIVED[a.type];
  const to = alertLink({ ref_kind: a.ref_kind, ref_id: a.ref_id ?? 0, task_id: a.task_id });
  const title = a.point_code ? `${a.point_code} ${a.point_name ?? ''} · ${label}` : a.task_id ? `작업 #${a.task_id} · ${label}` : label;
  const detail = a.detail ? (REASON_LABEL[a.detail] ?? a.detail) : '';
  return (
    <div className="cell rich">
      <span className="cell-icon" style={{ background: tone }}><Icon name={icon} size={18} /></span>
      <span className="cell-main">
        <span className="cell-title">{to ? <Link to={to}>{title}</Link> : title}</span>
        <span className="cell-sub">
          <MetaLine>
            {detail && <span className="meta-text">{detail}</span>}
            {a.task_id && <Meta icon="checklist">작업 #{a.task_id}</Meta>}
            {a.at && <Meta icon="clock">{fmtTime(a.at as string)} ({ago(a.at as string)})</Meta>}
          </MetaLine>
        </span>
      </span>
      {children && <span className="cell-actions">{children}</span>}
    </div>
  );
}
