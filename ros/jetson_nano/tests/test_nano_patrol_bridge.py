import math
import os
import shutil
import signal
import struct
import subprocess
import sys
import threading
import time
from contextlib import contextmanager
from types import SimpleNamespace
from unittest.mock import Mock, patch

import nano_patrol_bridge as b


def test_transform_round_trip():
    import pytest
    t = b.MapTransform(1., -2., 90.)
    x, y, yaw = t.to_server(1., 0., 0.)
    assert (x, y) == pytest.approx((1., -1.)) and yaw == pytest.approx(math.pi / 2)
    assert t.to_nano(x, y, yaw) == pytest.approx((1., 0., 0.))
    assert b.MapTransform.load('/nonexistent').to_server(.3, .4) == pytest.approx((.3, .4, 0.))


def test_stop_reasons_map_to_goal_states():
    assert b.stop_status('goal_reached', False) == ('SUCCEEDED', '')
    assert b.stop_status('no_clear_way', False) == ('ABORTED', 'BLOCKED_NO_PATH')
    assert b.stop_status('battery 10.6 V', False) == ('ABORTED', 'BATTERY_LOW')
    assert b.stop_status('goal_reached', True) == ('ABORTED', 'DRY_RUN')      # motors were off


def test_parse_drive_output():
    assert b.parse_drive_line("08:03:41 stop {'reason': 'goal_reached', 'counts': {}}") == ('stop', 'goal_reached')
    line = '08:03:39 left goal_turn | 앞: clear wall | 위치: -1.066 0.044 imu | 배터리: 11.84'
    assert b.parse_drive_line(line) == ('pose', (-1.066, .044))
    assert b.parse_drive_line('로그: Nano /tmp/x.jsonl') is None


def test_bridge_status_and_align():
    pose = dict(x_m=.1, y_m=.2, yaw_deg=0., std_m=.05, source='imu', since_marker_s=3.)
    assert b.bridge_status(pose, .5) == {'navReady': True, 'localized': True, 'poseQuality': .05}
    assert b.bridge_status(dict(pose, std_m=.4), 5.)['navReady'] is False
    assert b.align_result('START', pose)[0] == 'SUCCEEDED'
    assert b.align_result('START', dict(pose, since_marker_s=30.))[1] == 'MARKER_NOT_FOUND'
    assert b.align_result('END', pose)[1] == 'UNSUPPORTED'


def test_websocket_codec():
    assert b.ws_accept_key('dGhlIHNhbXBsZSBub25jZQ==') == 's3pPLMBiTxaQ9kYGzzhZRbK+xOo='   # RFC 6455 example
    payload = b'{"op":"subscribe"}'
    mask = b'\x01\x02\x03\x04'
    frame = struct.pack('!BB', 0x81, 0x80 | len(payload)) + mask + bytes(p ^ mask[i % 4] for i, p in enumerate(payload))
    buf = [frame]

    def read(n):
        data, buf[0] = buf[0][:n], buf[0][n:]
        return data
    assert b.ws_read_frame(read) == (1, payload, True)
    big = 'x' * 70000
    assert b.ws_frame(big)[:2] == bytes([0x81, 127])
    assert b.to_json_value({'data': b'\x00\xff', 'v': [1.5, float('nan')]}) == {'data': 'AP8=', 'v': [1.5, None]}


def test_teleop_keys_map_to_the_nano_drive_commands():
    assert b.teleop_command(.18, 0.) == (.04, 0.)
    assert b.teleop_command(-.18, 0.) == (-.04, 0.)
    assert b.teleop_command(0., -.9) == (0., -.5)
    assert b.teleop_command(0., 0.) == (0., 0.)


def test_peer_message_drops_points_on_the_nano_and_far_away():
    msg = b.peer_message((1., 2., 0.), [(0., 0.), (0.5, 0.), (5., 5.), (0.51, 0.01)], (0., 0.))
    assert msg['robots'][0]['radius_m'] == b.PEER_RADIUS_M and msg['robots'][0]['x'] == 1.
    assert msg['pts'] == [[0.5, 0.0]]


def test_client_frame_is_masked_and_readable():
    import io
    frame = b.ws_client_frame('{"op":"x"}')
    assert frame[1] & 0x80
    op, payload, fin = b.ws_read_frame(io.BytesIO(frame).read)
    assert op == 1 and payload == b'{"op":"x"}' and fin


def test_remaining_route_from_the_peer_on_and_empty_at_its_end():
    route = [(x / 100., 0.) for x in range(0, 201)]
    rest = b.remaining_route(route, (1., .05))
    assert rest[0] == [1.0, 0.0] and rest[-1] == [2.0, 0.0] and len(rest) == 11
    assert b.remaining_route(route, (1.9, 0.)) == []


def test_remaining_route_fills_in_long_theta_star_legs():
    rest = b.remaining_route([(0., 0.), (2., 0.), (2., 1.)], (0.5, 0.1))
    assert rest[0] == [0.5, 0.0] and rest[-1] == [2.0, 1.0]
    assert all(math.hypot(q[0] - p[0], q[1] - p[1]) <= .11 for p, q in zip(rest, rest[1:]))


def test_dodge_spot_steps_off_the_peer_route_and_not_toward_its_end():
    import nano_autonomy as na
    box = [[[-2., -2.], [2., -2.]], [[2., -2.], [2., 2.]], [[2., 2.], [-2., 2.]], [[-2., 2.], [-2., -2.]]]
    g = na.GoalPlanner(box, point=(0., 0.))
    route = [(x / 10., 0.) for x in range(-15, 16)]           # the peer drives along y = 0 to (1.5, 0)
    assert b.dodge_spot(g, (0., 1.), route, (-1.5, 0.)) is None   # already clear of it
    spot = b.dodge_spot(g, (0., .05), route, (-1.5, 0.))
    assert spot is not None
    clear = b.PEER_RADIUS_M + b.NANO_RADIUS_M + b.DODGE_MARGIN_M
    assert min(math.hypot(q[0] - spot[0], q[1] - spot[1]) for q in route) >= clear
    assert math.hypot(spot[0], spot[1] - .05) <= .65            # a short step, not across the room
    wall = box + [[[-2., .5], [2., .5]]]                        # no room on the +y side
    g2 = na.GoalPlanner(wall, point=(0., 0.))
    spot2 = b.dodge_spot(g2, (0., .05), route, (-1.5, 0.))
    assert spot2 is not None and spot2[1] < 0


def test_dodge_spot_clears_the_peer_goal_but_not_into_its_view():
    import nano_autonomy as na
    box = [[[-2., -2.], [2., -2.]], [[2., -2.], [2., 2.]], [[2., 2.], [-2., 2.]], [[-2., 2.], [-2., -2.]]]
    g = na.GoalPlanner(box, point=(0., 0.))
    goal = (0., 0.)                                           # the nano stands on the peer's goal
    spot = b.dodge_spot(g, goal, [goal], (-1.5, 0.), end_yaw=0.)   # it will face +x there
    assert spot is not None
    assert math.hypot(*spot) >= b.PEER_RADIUS_M + b.NANO_RADIUS_M + b.DODGE_MARGIN_M + .1
    assert abs(math.degrees(math.atan2(spot[1], spot[0]))) >= b.DODGE_VIEW_DEG


def wait_for_stop(control):
    with control.cv:
        assert control.cv.wait_for(lambda: not control.stopping, timeout=2.)


def test_wildcard_stops_external_drive_once_until_enabled_again():
    calls = []
    control = b.DriveControl(lambda: calls.append(now) or True, lambda: now)
    for now in range(60):
        if now == 0:
            control.status(True)
        control.cancel('*')
        wait_for_stop(control)
    assert calls == [0]
    control.status(False)
    control.status(True)
    control.cancel('*')
    wait_for_stop(control)
    assert calls == [0, 59]


def test_fresh_disabled_status_skips_ssh_but_stale_or_missing_needs_it():
    stop = Mock(return_value=True)
    now = 0.
    control = b.DriveControl(stop, lambda: now)
    control.status(False)
    now = 3.
    control.cancel('*')
    wait_for_stop(control)
    stop.assert_not_called()
    now = 3.01
    control.cancel('*')
    wait_for_stop(control)
    stop.assert_called_once()
    control = b.DriveControl(stop)
    control.cancel('*')
    wait_for_stop(control)
    assert stop.call_count == 2


def test_failed_external_stop_retries_without_another_wildcard():
    now = 0.
    calls = []

    def advance(seconds):
        nonlocal now
        now += seconds

    control = b.DriveControl(lambda: calls.append(now) or now >= 20., lambda: now, disable=Mock())
    control.closing.wait = advance
    control.status(True)
    control.cancel('*')
    wait_for_stop(control)
    assert calls == [0., 10., 20.]
    assert control.disable.call_count == 3 and not control.busy()


def test_still_enabled_needs_new_wildcard_and_ten_second_gap():
    now = 0.
    stop = Mock(return_value=True)
    control = b.DriveControl(stop, lambda: now, disable=Mock())
    control.status(True)
    control.cancel('*')
    wait_for_stop(control)
    for now in range(1, 10):
        control.status(True)
        assert control.stopped == (now <= 3)
        control.cancel('*')
        wait_for_stop(control)
    stop.assert_called_once()
    now = 10.
    control.status(True)
    control.cancel('*')
    wait_for_stop(control)
    assert stop.call_count == 2 and control.disable.call_count == 11


def test_enabled_again_during_ssh_is_not_lost_on_success():
    now = 0.

    def stop():
        control.status(False)
        control.status(True)
        return True

    control = b.DriveControl(Mock(side_effect=stop), lambda: now)
    control.status(True)
    control.cancel('*')
    wait_for_stop(control)
    assert not control.stopped
    now = 9.
    control.cancel('*')
    wait_for_stop(control)
    control.stop.assert_called_once()
    now = 10.
    control.cancel('*')
    wait_for_stop(control)
    assert control.stop.call_count == 2


def test_enabled_after_release_does_not_stop_new_drive_without_cancel():
    now = 0.
    control = b.DriveControl(Mock(return_value=True), lambda: now, disable=Mock())
    control.cancel('*')
    wait_for_stop(control)
    control.status(False)
    for now in range(1, 31):
        control.status(True)
    wait_for_stop(control)
    assert not control.busy() and not control.stopped
    control.stop.assert_called_once()
    control.disable.assert_called_once()


def test_one_stop_worker_and_cancel_while_waiting_for_it():
    entered, release = threading.Event(), threading.Event()

    def stop():
        entered.set()
        return release.wait(3.)

    control = b.DriveControl(Mock(side_effect=stop))
    control.cancel('*')
    try:
        assert entered.wait(2.)
        control.cancel('*')
        job, _ = control.reserve('A')
        spawn = Mock()
        worker = threading.Thread(target=control.start, args=(job, spawn))
        worker.start()
        control.cancel('A')
        worker.join(2.)
        assert not worker.is_alive()
        spawn.assert_not_called()
        control.stop.assert_called_once()
    finally:
        release.set()
        wait_for_stop(control)


def test_goal_after_stop_waits_and_rearms_ssh():
    release = threading.Event()
    stop = Mock(side_effect=lambda: release.wait(3.))
    control = b.DriveControl(stop)
    control.cancel('*')
    job, _ = control.reserve('A')
    started = []
    worker = threading.Thread(target=control.start, args=(job, lambda: started.append(control.stopping)))
    worker.start()
    release.set()
    worker.join(2.)
    assert started == [False]
    control.cancel('*')
    wait_for_stop(control)
    assert stop.call_count == 2


def test_reserve_duplicate_busy_cancel_before_spawn_and_finish_once():
    control = b.DriveControl(Mock())
    job, reply = control.reserve('A')
    assert reply == 'ACTIVE'
    assert control.reserve('A') == (None, 'ACTIVE')
    assert control.reserve('B') == (None, 'BUSY')
    assert not control.cancel('B') and not job.cancelled.is_set()
    assert control.cancel('A')
    assert control.reserve('A') == (None, None)
    spawn = Mock()
    assert control.start(job, spawn) is None
    spawn.assert_not_called()
    assert control.finish(job) and not control.finish(job)
    control.stop.assert_not_called()


def test_cancel_after_failed_attempt_prevents_resume():
    control = b.DriveControl(lambda: True)
    job, _ = control.reserve('A')
    spawn = Mock(return_value=Mock(**{"poll.return_value": 1}))
    control.start(job, spawn)
    control.cancel('A')
    assert job.cancelled.wait(1.)
    assert control.start(job, spawn) is None
    spawn.assert_called_once()
    wait_for_stop(control)


def test_dodge_cancel_during_spawn():
    control = b.DriveControl(Mock(return_value=True))
    job, _ = control.reserve(None)
    proc = Mock()

    def spawn():
        assert control.reserve('A') == (None, 'BUSY')
        assert not control.cancel('A')
        control.cancel('*')
        return proc

    with patch.object(b, 'terminate_drive') as terminate:
        control.start(job, spawn)
        terminate.assert_called_once_with(proc)
    wait_for_stop(control)
    assert job.cancelled.is_set()
    control.stop.assert_called_once()


def test_teleop_rearms_stop_even_before_next_status():
    control = b.DriveControl(Mock(return_value=True))
    control.cancel('*')
    wait_for_stop(control)
    control.status(False)
    control.teleop_started()
    control.cancel('*', teleop=True)
    wait_for_stop(control)
    assert control.stop.call_count == 2


def started_drive(control):
    job, _ = control.reserve('A')
    control.start(job, lambda: Mock(**{'poll.return_value': 0}))
    return job


def test_cancel_started_goal_disables_before_ssh():
    calls = []
    control = b.DriveControl(lambda: calls.append('ssh') or True, disable=lambda: calls.append('off'))
    started_drive(control)
    control.cancel('A')
    wait_for_stop(control)
    assert calls == ['off', 'ssh']


def test_single_cancel_retries_after_job_has_finished():
    now = 0.
    attempts = []

    def advance(seconds):
        nonlocal now
        now += seconds

    control = b.DriveControl(lambda: attempts.append(now) or len(attempts) == 3, lambda: now,
                             disable=Mock(), warn=Mock())
    control.closing.wait = advance
    job = started_drive(control)
    control.cancel('A')
    control.finish(job)
    wait_for_stop(control)
    assert attempts == [0., 10., 20.] and control.disable.call_count == 3
    control.warn.assert_not_called()


def test_retries_still_block_all_motion_after_one_minute_and_warn_once():
    now = 0.
    attempts = []
    waiting, resume = threading.Event(), threading.Event()

    def advance(seconds):
        nonlocal now
        now += seconds

    def stop():
        attempts.append(now)
        if now >= 130.:
            waiting.set()
            resume.wait(3.)
            return True
        return False

    control = b.DriveControl(stop, lambda: now, disable=Mock(), warn=Mock())
    control.closing.wait = advance
    job = started_drive(control)
    control.cancel('A')
    control.finish(job)
    try:
        assert waiting.wait(2.)
        assert attempts == list(range(0, 131, 10))
        assert control.disable.call_count == len(attempts)
        assert control.busy() and 'SSH 연결' in control.teleop_block_reason()
        assert control.reserve('B') == (None, 'NAV_FAILED')
        assert control.reserve(None) == (None, 'NAV_FAILED')
        control.warn.assert_called_once()
    finally:
        resume.set()
        wait_for_stop(control)
    assert not control.busy() and control.teleop_block_reason() is None
    new, reply = control.reserve('C')
    spawn = Mock()
    assert reply == 'ACTIVE'
    control.start(new, spawn)
    spawn.assert_called_once()
    control.warn.assert_called_once()


def test_first_failure_rejects_waiting_goal_and_new_goal_until_success():
    release, waiting, resume = threading.Event(), threading.Event(), threading.Event()

    def stop():
        if not waiting.is_set():
            release.wait(3.)
            return False
        return True

    control = b.DriveControl(Mock(side_effect=stop), disable=Mock())
    control.closing.wait = lambda seconds: waiting.set() or not resume.wait(3.)
    control.cancel('*')
    pending, reply = control.reserve('B')
    assert reply == 'ACTIVE'
    spawn, result = Mock(), []

    def start():
        try:
            control.start(pending, spawn)
        except RuntimeError as error:
            result.append(str(error))

    worker = threading.Thread(target=start)
    worker.start()
    release.set()
    try:
        assert waiting.wait(2.) and control.busy()
        worker.join(1.)
        assert not worker.is_alive() and result == ['젯봇의 정지를 확인하지 못해 출발하지 않았습니다']
        spawn.assert_not_called()
        assert control.reserve('B') == (None, None)
        assert control.finish(pending)
        assert control.reserve('C') == (None, 'NAV_FAILED')
        assert 'SSH 연결' in control.teleop_block_reason()
        control.disable.assert_called_once()
    finally:
        resume.set()
        wait_for_stop(control)
    assert control.stop.call_count == control.disable.call_count == 2
    assert not control.busy() and control.teleop_block_reason() is None


def test_waiting_goal_cannot_start_even_if_retry_won_the_race():
    control = b.DriveControl(Mock(side_effect=[False, True]))
    control.closing.wait = lambda seconds: False
    with control.cv:
        control.cancel('*')
        job, _ = control.reserve('A')
    wait_for_stop(control)
    spawn = Mock()
    try:
        control.start(job, spawn)
    except RuntimeError as error:
        assert str(error) == b.STOP_UNCONFIRMED
    else:
        raise AssertionError('첫 실패 전에 등록한 목표가 거절되지 않았습니다')
    spawn.assert_not_called()


def test_cancel_waiting_goal_does_not_interrupt_or_extend_retries():
    control = b.DriveControl(Mock(side_effect=[False, True]), disable=Mock())
    control.closing.wait = lambda seconds: False
    job = started_drive(control)
    with control.cv:
        control.cancel('A')
        control.finish(job)
        pending, _ = control.reserve('B')
        control.cancel('B')
        control.disable.assert_called_once()
    wait_for_stop(control)
    spawn = Mock()
    assert pending.cancelled.is_set() and control.start(pending, spawn) is None
    spawn.assert_not_called()
    assert control.stop.call_count == control.disable.call_count == 2


def test_repeated_wildcards_share_one_retry_worker():
    now = 0.
    threads = []

    def stop():
        threads.append(threading.current_thread())
        return now >= 20.

    def tick(seconds):
        nonlocal now
        for _ in range(int(seconds)):
            now += 1.
            control.cancel('*')

    control = b.DriveControl(stop, lambda: now, disable=Mock())
    control.closing.wait = tick
    started_drive(control)
    control.cancel('*')
    wait_for_stop(control)
    assert len(threads) == 3 and len(set(threads)) == 1
    assert control.disable.call_count == 23  # 전체 취소 21회와 자동 재시도 2회


def test_no_motor_or_ssh_for_unstarted_or_unrelated_goal():
    control = b.DriveControl(Mock(), disable=Mock())
    pending, _ = control.reserve('B')
    control.cancel('B')
    control.finish(pending)
    job = started_drive(control)
    assert not control.cancel('B') and not job.cancelled.is_set()
    control.disable.assert_not_called()
    control.stop.assert_not_called()


def test_early_cancel_and_late_duplicate_cannot_start():
    control = b.DriveControl(Mock(return_value=True), disable=Mock())
    assert not control.cancel('early')
    assert control.reserve('early') == (None, 'CANCELED')
    job = started_drive(control)
    assert not control.cancel('other')
    assert not job.cancelled.is_set()
    control.disable.assert_not_called()
    control.stop.assert_not_called()
    control.cancel('A')
    control.finish(job)
    wait_for_stop(control)
    for goal in ('early', 'other', 'A'):
        assert control.reserve(goal) == (None, 'CANCELED')
    assert not control.busy()
    control.stop.assert_called_once()


def test_wildcard_remembers_only_cancelled_goal_and_keeps_last_100_ids():
    control = b.DriveControl(Mock(return_value=True))
    job = started_drive(control)
    control.cancel('*')
    control.finish(job)
    wait_for_stop(control)
    assert control.reserve('A') == (None, 'CANCELED')
    assert '*' not in control.cancelled_ids
    for i in range(99):
        control.cancel(str(i))
    control.cancel('0')
    assert control.reserve('A') == (None, 'CANCELED')
    control.cancel('99')
    assert len(control.cancelled_ids) == 100
    assert control.reserve('99') == (None, 'CANCELED')
    assert control.reserve('A')[1] == 'ACTIVE'


def test_shutdown_interrupts_external_stop_retry_wait():
    waiting = threading.Event()
    control = b.DriveControl(Mock(return_value=False), disable=Mock())
    wait = control.closing.wait
    control.closing.wait = lambda seconds: waiting.set() or wait(seconds)
    control.status(True)
    control.cancel('*')
    assert waiting.wait(2.)
    control.shutdown()
    control.stop.assert_called_once()
    control.disable.assert_called_once()
    assert not control.stopping


def test_shutdown_interrupts_retry_wait():
    waiting = threading.Event()
    control = b.DriveControl(Mock(return_value=False), disable=Mock(), warn=Mock())
    wait = control.closing.wait
    control.closing.wait = lambda seconds: waiting.set() or wait(seconds)
    started_drive(control)
    control.cancel('A')
    assert waiting.wait(2.)
    control.shutdown()
    control.stop.assert_called_once()
    control.disable.assert_called_once()
    control.warn.assert_not_called()
    assert not control.stopping


def run_script(control, goal_id, lines, code):
    """nano_drive.sh의 출력과 종료 코드를 흉내 내 run_drive를 한 번 실행한다."""
    job = control.current or control.reserve(goal_id)[0]
    with patch.object(b.subprocess, 'Popen') as spawn:
        proc = spawn.return_value
        proc.__enter__ = proc.__exit__ = Mock(return_value=False)
        proc.stdout, proc.returncode = lines, code
        proc.poll.return_value = code
        return job, b.run_drive(control, job, ['nano_drive.sh', 'go', '1:2'])


def test_busy_robot_is_reported_without_retry_or_stop():
    control = b.DriveControl(Mock(), disable=Mock())
    job, reason = run_script(control, 'A', ['로그: Nano /tmp/a.jsonl\n'], b.BUSY_EXIT)
    assert not b.drive_crashed(reason)
    assert b.stop_status(reason, False) == ('ABORTED', 'BUSY')
    assert control.cancel('A') and job.cancelled.is_set()       # 거절된 뒤의 취소는 다른 PC의 주행을 멈추지 않음
    assert control.finish(job, 'ABORTED') and control.reserve('B')[1] == 'ACTIVE'
    control.stop.assert_not_called()
    control.disable.assert_not_called()


def test_drive_stopped_by_another_pc_does_not_resume():
    accepted, stopped = b.DRIVE_ACCEPTED + '\n', b.DRIVE_STOPPED + '\n'
    for lines, code, state in (([accepted, stopped], 143, ('CANCELED', '')),          # 준비 중(run.sh)에 정지
                               ([accepted, stopped], 130, ('CANCELED', '')),          # 준비 중(파이썬)에 정지
                               ([accepted, "10:00:09 stop {'reason': 'check_error x'}\n", stopped], 1, ('CANCELED', '')),
                               ([accepted, "10:00:09 stop {'reason': 'goal_reached'}\n", stopped], 0, ('SUCCEEDED', ''))):
        control = b.DriveControl(Mock(return_value=True), disable=Mock())
        _, reason = run_script(control, 'A', lines, code)
        assert not b.drive_crashed(reason) and b.stop_status(reason, False) == state
        wait_for_stop(control)
    for lines in ([accepted], [accepted, "10:00:09 stop {'reason': 'check_error x'}\n"]):     # 정지가 아닌 오류
        control = b.DriveControl(Mock(return_value=True), disable=Mock())
        assert b.drive_crashed(run_script(control, 'A', lines, 1)[1])
        wait_for_stop(control)


def test_external_stop_pauses_dodge_even_when_goal_result_is_known():
    for reason, state in [('goal_reached', 'SUCCEEDED'), ('error enable failed', 'ABORTED'),
                          ('check_error x', 'CANCELED')]:
        control = b.DriveControl(Mock())
        job, _ = control.reserve('A')
        dodge = dict(paused=False)
        with patch.object(b.subprocess, 'Popen') as spawn:
            proc = spawn.return_value
            proc.stdout = [b.DRIVE_ACCEPTED, "10:00:09 stop " + str(dict(reason=reason)), b.DRIVE_STOPPED]
            proc.returncode = 0
            result = b.drive_with_pause(control, job, ['go'], dodge)
        assert b.stop_status(result, False)[0] == state
        assert dodge['paused'] and not b.drive_crashed(result)


@contextmanager
def fake_nano(tmp_path):
    """실제 셸을 쓰되 외부 명령은 임시 폴더의 모의 프로그램만 실행한다."""
    tools = tmp_path / 'bin'
    tools.mkdir()
    for name in ('bash', 'dirname', 'date', 'grep', 'cat', 'mktemp', 'rm', 'mv'):
        (tools / name).symlink_to(shutil.which(name))
    (tools / 'python3').symlink_to(sys.executable)
    ssh = tools / 'ssh'
    ssh.write_text(r'''#!/bin/bash
[[ " $* " == *" -O check "* ]] && exit 0
cmd="${!#}"
cmd="${cmd//\/tmp\/jetbot-/$HOME\/jetbot-}"
[[ "$CASE" == lost && "$cmd" == *run.sh*--execute* ]] && { echo lost >> "$HOME/runs"; exit 255; }
[[ "$cmd" != *"/tmp/jetbot-"* ]] || exit 2
flock() {
    # 다른 go가 정지 잠금을 잠깐 잡거나 주행 잠금에서 거절되는 상황
    if [[ "$CASE" == second && "$2" == 9 ]]; then return 1; fi
    if [[ "$CASE" == overlap && "$2" == *jetbot-stop.lock ]]; then return 1; fi
    return 0
}
sleep() { :; }
mv() { command mv -f "$2" "$3"; }
docker() {
    # SSH가 끊겨 주행 잠금은 풀렸지만 컨테이너 안에 주행이 남은 경우
    if [[ "$*" == *'pgrep -f'* && "$*" != *pkill* && ! -e "$HOME/runs" ]]; then
        if [[ "$CASE" == orphan ]]; then
            pgrep() { return 0; }
            (eval "$5")
            return $?
        fi
        [[ "$CASE" != unknown ]] || return 1
    fi
    [[ "$*" == *run.sh* && "$*" == *"bash /config/"* && "$*" != *"sh -c"* ]] || return 0
    echo go >> "$HOME/runs"
    if [[ "$CASE" == overlap ]]; then
        echo '{"time_utc":"2026-12-27T10:00:09","event":"stop","reason":"check_error x"}'
        return 1
    fi
    [[ "$CASE" != done ]] || echo '{"time_utc":"2026-12-27T10:00:09","event":"stop","reason":"goal_reached"}'
    [[ "$CASE" != disable_failed ]] || echo '{"time_utc":"2026-12-27T10:00:09","event":"stop","reason":"goal_reached (stop: disable failed)"}'
    return 255
}
eval "$cmd"
''')
    ssh.chmod(0o700)
    halt = tmp_path / 'jetbot_ros2' / 'jetbotctl'
    halt.parent.mkdir()
    halt.write_text('#!/bin/bash\necho halt >> "$HOME/runs"\n')
    halt.chmod(0o700)
    script = str(b.PROJECT / 'nano_drive.sh')
    env = dict(HOME=str(tmp_path), PATH=str(tools), NANO_IP='fake', NANO_NO_LAPTOP='1',
               NANO_MAP='school', JETBOT_SSH_TARGET='fake', PYTHONDONTWRITEBYTECODE='1')
    with patch.dict(os.environ, env, clear=True):
        def run(case, *args, **options):
            return subprocess.run([script, *args], env=dict(os.environ, CASE=case, **options),
                                  capture_output=True, text=True, timeout=5)
        yield script, run


def test_changed_ticket_after_acceptance_cannot_restart(tmp_path):
    with fake_nano(tmp_path) as (script, run):
        def recover(job):
            assert run('external', 'stop').returncode == 0
            # 그사이 다른 PC가 출발하고 도착해 정지 시각 대신 새 번호가 남았다.
            assert run('done', 'go', '25', NANO_DRIVE_ID='b' * 32).returncode == 255
            return b.nano_stop(Mock(), job)

        control = b.DriveControl(Mock(), recover=recover)
        job, _ = control.reserve('A')
        dodge = dict(paused=False)
        reason = b.drive_with_pause(control, job, [script, 'go', '24'], dodge)
        assert reason == 'interrupted' and dodge['paused']
        assert (tmp_path / 'jetbot-drive.ticket').read_text().strip() != job.ticket


def test_stop_before_the_first_answer_survives_another_drive(tmp_path):
    with fake_nano(tmp_path) as (script, run):
        def recover(job):
            assert run('external', 'stop').returncode == 0
            # 답을 받기 전에 끊긴 사이, 정지한 뒤 다른 PC가 출발하고 도착했다.
            assert run('done', 'go', '25', NANO_DRIVE_ID='b' * 32).returncode == 255
            return b.nano_stop(Mock(), job)

        control = b.DriveControl(Mock(), recover=recover)
        job, _ = control.reserve('A')
        dodge = dict(paused=False)
        with patch.dict(os.environ, CASE='lost'):
            assert b.drive_with_pause(control, job, [script, 'go', '24'], dodge) == 'interrupted'
        assert job.external_stop and dodge['paused']
        assert (tmp_path / 'runs').read_text().split() == ['lost', 'halt', 'go', 'halt']


def test_recovery_checks_other_drive_even_without_lock(tmp_path):
    with fake_nano(tmp_path) as (_, run):
        (tmp_path / 'jetbot-drive.ticket').write_text('b' * 32 + '\n')
        result = run('orphan', 'stop', NANO_RECOVERY_ID='a' * 32, NANO_RECOVERY_AGE='1')
        assert (tmp_path / 'runs').read_text().split() == ['halt']
        assert result.returncode == 79


def test_failed_process_check_is_not_a_confirmed_stop(tmp_path):
    with fake_nano(tmp_path) as (_, run):
        result = run('unknown', 'stop', NANO_RECOVERY_ID='a' * 32, NANO_RECOVERY_AGE='1')
        assert (tmp_path / 'runs').read_text().split() == ['halt']
        assert result.returncode == 1


def test_stop_after_lost_ssh_reply_and_competing_go(tmp_path):
    with fake_nano(tmp_path) as (script, run):
        # 이미 주행 중인 PC와 다른 PC의 go가 겹쳐도 정지 처리는 하지 않는다.
        first = run('overlap', 'go', '24', NANO_DRIVE_ID='a' * 32)
        assert first.returncode == 1 and b.DRIVE_ACCEPTED in first.stdout
        assert b.DRIVE_STOPPED not in first.stdout
        second = run('second', 'go', '25', NANO_DRIVE_ID='b' * 32)
        assert second.returncode == 75
        ticket = tmp_path / 'jetbot-drive.ticket'
        assert ticket.read_text().strip() == 'a' * 32

        # 끊김만 있으면 복구 정지 뒤 재시도한다. 외부 stop이 오면 같은 번호로는 출발하지 않는다.
        control = b.DriveControl(Mock(), recover=lambda job: b.nano_stop(Mock(), job))
        job, _ = control.reserve('A')
        dodge = dict(paused=False)
        assert b.drive_with_pause(control, job, [script, 'go', '24'], dodge) is None
        assert job.resume and not dodge['paused'] and ticket.read_text().strip() == job.ticket
        assert b.drive_with_pause(control, job, [script, 'go', '24'], dodge) is None
        assert run('external', 'stop').returncode == 0
        assert b.drive_with_pause(control, job, [script, 'go', '24'], dodge) == 'interrupted'
        assert dodge['paused'] and ticket.read_text() == 'stopped\n'
        assert (tmp_path / 'runs').read_text().splitlines() == ['go', 'go', 'halt', 'go', 'halt', 'halt']

        # 정지 알림까지 유실된 경우, 재접속한 복구 명령이 외부 정지를 알아낸다.
        def recover(current):
            assert run('external', 'stop').returncode == 0
            return b.nano_stop(Mock(), current)

        control = b.DriveControl(Mock(), recover=recover)
        job, _ = control.reserve('B')
        dodge = dict(paused=False)
        assert b.drive_with_pause(control, job, [script, 'go', '24'], dodge) == 'interrupted'
        assert job.external_stop and dodge['paused'] and ticket.read_text() == 'stopped\n'

        # 받아들여지기 전에 끊기면 젯봇에 번호가 없다. 요청한 뒤에 정지한 기록이 있을 때만 다시 출발하지 않는다.
        # 다른 주행의 번호나 오래전 정지는 상관없다. 정지한 뒤 다른 주행이 번호를 덮었어도 정지한 때는 남는다.
        now, stop_time = int(time.time()), tmp_path / 'jetbot-stop.time'
        for before, stopped_at, resumes in [(None, None, True), ('c' * 32, None, True), ('stopped', now - 60, True),
                                            ('stopped', now, False), ('c' * 32, now, False)]:
            for file, text in ((ticket, before), (stop_time, stopped_at)):
                file.unlink(missing_ok=True)
                if text:
                    file.write_text('%s\n' % text)
            control = b.DriveControl(Mock(), recover=lambda job: b.nano_stop(Mock(), job))
            job, _ = control.reserve('C')
            dodge = dict(paused=False)
            with patch.dict(os.environ, CASE='lost'):
                assert b.drive_with_pause(control, job, [script, 'go', '24'], dodge) == (None if resumes else 'interrupted')
            assert job.external_stop is dodge['paused'] is (not resumes)
            assert (ticket.read_text().strip() == job.ticket) is resumes
            if resumes:                                 # 다시 출발하기 직전에 정지해도 알아본다
                assert run('external', 'stop').returncode == 0
                assert b.drive_with_pause(control, job, [script, 'go', '24'], dodge) == 'interrupted'

        # 터미널: 도착 기록을 받았으면 SSH가 끊겨도 정지를 보내지 않는다.
        runs = tmp_path / 'runs'
        for case, sent in [('done', ['go']), ('cut', ['go', 'halt']), ('disable_failed', ['go', 'halt'])]:
            runs.write_text('')
            assert run(case, 'go', '24').returncode == (255 if case == 'done' else 76)
            assert runs.read_text().split() == sent


def test_cut_off_drive_is_stopped_at_once_and_resumes_only_after_that():
    waiting, resume = threading.Event(), threading.Event()
    control = b.DriveControl(Mock(side_effect=lambda: waiting.set() or resume.wait(2.)), disable=Mock())
    job, reason = run_script(control, 'A', [b.DRIVE_ACCEPTED + '\n'], 255)     # 첫 기록 전에 끊김
    assert reason is None and b.drive_crashed(reason)
    assert waiting.wait(1.) and control.stopping
    control.disable.assert_called_once()
    started = []
    worker = threading.Thread(target=lambda: started.append(control.start(job, lambda: '재출발')))
    worker.start()
    worker.join(.1)
    assert not started
    resume.set()
    worker.join(2.)
    assert started == ['재출발']
    control.stop.assert_called_once()


def test_cut_off_drive_blocks_everything_until_stop_is_confirmed():
    waiting, resume = threading.Event(), threading.Event()
    control = b.DriveControl(Mock(side_effect=[False, True]), disable=Mock())
    control.closing.wait = lambda seconds: waiting.set() or not resume.wait(2.)

    def cut():
        yield b.DRIVE_ACCEPTED + '\n'
        raise OSError('읽기 실패')

    try:
        run_script(control, 'A', cut(), None)
        raise AssertionError('읽기 오류가 사라졌습니다')
    except OSError:
        pass
    try:
        assert waiting.wait(1.)
        try:
            control.start(control.current, Mock())
            raise AssertionError('정지를 확인하지 않고 다시 출발했습니다')
        except RuntimeError as error:
            assert str(error) == b.STOP_UNCONFIRMED
        control.finish(control.current)
        assert control.reserve('B') == (None, 'NAV_FAILED') and control.teleop_block_reason()
    finally:
        resume.set()
        wait_for_stop(control)
    assert control.stop.call_count == 2 and control.reserve('B')[1] == 'ACTIVE'


def test_finished_or_never_started_drive_needs_no_stop():
    accepted = b.DRIVE_ACCEPTED + '\n'
    for lines, code in (([accepted, "10:00:09 stop {'reason': 'goal_reached'}\n"], 0),
                        ([accepted, "10:00:09 stop {'reason': 'check_error x'}\n"], 1),
                        ([accepted, "10:00:09 stop {'reason': 'goal_reached'}\n"], b.SSH_CUT_EXIT),
                        ([], 1)):                                       # 접속하지 못했거나 젯봇이 출발을 거절함
        control = b.DriveControl(Mock(), disable=Mock())
        run_script(control, 'A', lines, code)
        assert not control.stopping
        control.stop.assert_not_called()


def test_link_cut_before_the_answer_is_stopped_like_a_drive():
    control = b.DriveControl(Mock(return_value=True), disable=Mock())
    run_script(control, 'A', [], b.SSH_CUT_EXIT)       # 젯봇의 답을 하나도 못 받음
    wait_for_stop(control)
    control.stop.assert_called_once()
    control.disable.assert_called_once()


def test_cancel_after_the_end_record_leaves_other_drives_alone():
    control = b.DriveControl(Mock(return_value=True), disable=Mock())

    def lines():
        yield b.DRIVE_ACCEPTED + '\n'
        yield "10:00:09 stop {'reason': 'goal_reached'}\n"
        assert control.cancel('A')                 # 출력이 닫히기 전에 온 취소
    job, _ = run_script(control, 'A', lines(), 0)
    assert job.cancelled.is_set() and not control.stopping
    control.stop.assert_not_called()
    control.disable.assert_not_called()


def test_arrival_with_motors_left_on_counts_only_after_a_confirmed_stop():
    for confirmed in (True, False):
        control = b.DriveControl(Mock(return_value=confirmed), disable=Mock())
        job, reason = run_script(control, 'A', [
            b.DRIVE_ACCEPTED + '\n', "10:00:09 stop {'reason': 'goal_reached (stop: disable failed)', 'counts': {}}\n"], 0)
        assert b.stop_status(reason, False) == ('SUCCEEDED', '')
        assert control.settled(job) is confirmed
        control.stop.assert_called_once()
        control.disable.assert_called_once()
        assert control.shutdown() is confirmed


def test_motors_enabled_elsewhere_during_the_stop_mean_not_stopped():
    for later, stopped in ((True, False), (False, True)):       # 켜진 채로 끝남, 정지하면서 다시 꺼짐
        stop = Mock(side_effect=lambda: [control.status(v) for v in (False, True, later)])
        control = b.DriveControl(stop, disable=Mock())
        job, reason = run_script(control, 'A', [
            b.DRIVE_ACCEPTED + '\n', "10:00:09 stop {'reason': 'goal_reached (stop: disable failed)'}\n"], 0)
        assert b.stop_status(reason, False) == ('SUCCEEDED', '') and control.settled(job) is stopped
        control.finish(job)
        control.status(True)
        new, _ = control.reserve('B')                           # 다음 주행에는 남지 않음
        control.start(new, Mock)
        assert control.settled(new)
        job, control = None, b.DriveControl(stop, disable=Mock())
        started_drive(control)
        assert control.shutdown() is stopped


def test_missing_motor_field_does_not_hide_reactivation():
    def stop():
        for state in (False, None, True):
            control.status(state)
        return True

    control = b.DriveControl(stop)
    job, _ = run_script(control, 'A', [
        b.DRIVE_ACCEPTED, "10:00:09 stop {'reason': 'goal_reached (stop: disable failed)'}"], 0)
    assert not control.settled(job)
    control.status(False)
    assert control.settled(job)


def test_missing_field_just_before_stop_does_not_erase_off():
    control = b.DriveControl(lambda: control.status(True) or True)
    job = started_drive(control)
    control.status(False)
    control.status(None)
    control.ended(job, cut=True)
    assert not control.settled(job)


def test_shutdown_keeps_processing_status_until_stop_finishes():
    for last in (True, False):
        processed = threading.Event()
        control = b.DriveControl(lambda: processed.wait(2.))
        started_drive(control)
        states = iter([False, None, True, last])

        def spin():
            if not processed.is_set():
                state = next(states, 'end')
                if state == 'end':
                    processed.set()
                else:
                    control.status(state)
            else:
                wait_for_stop(control)

        assert control.shutdown(pump=spin) is not last
        assert processed.is_set() and not control.stop_failed


def test_idle_bridge_closes_quietly_while_another_pc_drives():
    control = b.DriveControl(lambda: [control.status(state) for state in (False, True)])
    job, _ = run_script(control, 'A', [
        b.DRIVE_ACCEPTED, "10:00:09 stop {'reason': 'goal_reached (stop: disable failed)'}"], 0)
    assert not control.settled(job)              # 정지하는 동안 다른 PC가 모터를 켬
    control.finish(job)
    assert control.shutdown()                    # 이 브리지는 정지할 것이 없으므로 경고하지 않는다


def test_teleop_release_repeats_until_the_motors_are_off():
    now = [0.]
    control = b.DriveControl(Mock(return_value=True), clock=lambda: now[0])
    control.teleop_started()
    control.status(True)
    send, tele = Mock(return_value=False), dict(pub=Mock(), last=0.)
    drop = Mock(side_effect=lambda: tele.update(pub=None))

    def tick(t):
        now[0] = t
        b.release_idle_keys(tele, control, drop, send, Mock, t)

    tick(1.)
    tele['pub'].publish.assert_called_once()     # 손을 떼면 속도 0, 5초 뒤에 발행기 반납
    tick(6.)
    assert tele['pub'] is None and send.call_count == 1
    assert control.busy() and control.teleop_block_reason() and control.reserve(None) == (None, 'BUSY')
    tick(6.5)
    assert send.call_count == 1
    tick(7.)                                     # 보내지 못함 → 다시
    send.return_value = True
    tick(8.)
    send.call_args.args[0](False)                # 실패 응답 → 다시
    tick(9.)
    tick(10.)                                    # 답 없음 → 다시
    assert send.call_count == 5
    late = send.call_args.args[0]
    control.status(False)                        # 답이 없어도 꺼졌다는 상태가 오면 끝난다
    control.status(True)                         # 그 뒤 다른 곳에서 켠 모터는 건드리지 않는다
    tick(12.)
    assert send.call_count == 5 and not control.busy() and '다른 곳' in control.teleop_block_reason()
    drop.assert_called_once()

    control.release_teleop(send, begin=True)     # 새 조종의 끄기는 이전 조종의 늦은 답으로 끝나지 않는다
    late(True)
    assert control.busy()
    send.call_args.args[0](True)
    assert not control.busy()
    control.release_teleop(send, begin=True)
    control.cancel('*')
    wait_for_stop(control)
    assert not control.busy() and control.stop.call_count == 1


def test_late_teleop_reply_cannot_release_a_newer_motor_off_request():
    now, replies = [0.], []
    control = b.DriveControl(Mock(), clock=lambda: now[0])
    control.release_teleop(replies.append, begin=True)
    now[0] += 1.
    control.release_teleop(replies.append)
    replies[0](True)
    assert control.busy() and control.teleop_block_reason()
    replies[1](True)
    assert not control.busy()

    # 재전송 자체가 안 됐으면 앞의 요청이 마지막으로 보낸 끄기다.
    control.release_teleop(replies.append, begin=True)
    now[0] += 1.
    control.release_teleop(lambda done: False)
    replies[2](True)
    assert not control.busy()


def test_goal_after_arrow_keys_waits_for_the_motors_instead_of_being_refused():
    def begin():
        control = b.DriveControl(Mock(return_value=True))
        control.release_teleop(Mock(return_value=True), begin=True)
        job, reply = control.reserve('A')
        assert reply == 'ACTIVE'
        spawn, result = Mock(), []

        def go():
            try:
                result.append(control.start(job, spawn))
            except RuntimeError as error:
                result.append(str(error))
        thread = threading.Thread(target=go)
        thread.start()
        thread.join(.1)
        assert thread.is_alive() and not spawn.called
        return control, spawn, result, thread

    control, spawn, result, thread = begin()
    control.status(False)
    thread.join(2.)
    assert result == [spawn.return_value]

    def disconnect(control):
        link = b.ServerLink(control, clock=iter([0., b.SERVER_LOST_S]).__next__)
        link.tick(False)
        assert link.tick(False)

    for stop in (lambda c: c.cancel('A'), lambda c: c.cancel('*'), lambda c: c.shutdown(), disconnect):
        control, spawn, result, thread = begin()
        stop(control)
        thread.join(2.)
        assert result == [None] and not spawn.called
        wait_for_stop(control)

    with patch.object(b, 'TELEOP_OFF_WAIT_S', .3):
        control, spawn, result, thread = begin()
        thread.join(2.)
        assert result == [b.TELEOP_OFF_UNCONFIRMED] and not spawn.called


def test_dry_run_never_sends_a_stop():
    for end in (lambda c: c.cancel('A'), lambda c: c.cancel_own(), lambda c: c.shutdown()):
        control = b.DriveControl(Mock(), disable=Mock(), dry=True)
        job, _ = control.reserve('A')
        proc = Mock()
        control.start(job, lambda: proc)
        with patch.object(b, 'terminate_drive') as terminate:
            assert end(control) and job.cancelled.is_set()
            terminate.assert_called_once_with(proc)             # 이 PC의 실행만 끝냄
        control.ended(job, cut=True)
        control.stop.assert_not_called()
        control.disable.assert_not_called()
    control = b.DriveControl(Mock(), disable=Mock(), dry=True)
    run_script(control, 'A', [], b.SSH_CUT_EXIT)
    control.stop.assert_not_called()


def test_wildcard_still_stops_other_drives_during_a_dry_run():
    control = b.DriveControl(Mock(return_value=True), disable=Mock(), dry=True)
    control.status(True)                                        # 다른 PC가 켠 모터
    job, _ = control.reserve('A')
    control.start(job, lambda: Mock(**{'poll.return_value': 0}))
    assert control.cancel('*') and job.cancelled.is_set()
    wait_for_stop(control)
    control.stop.assert_called_once()
    control.disable.assert_called_once()


def test_closing_after_a_rejected_or_finished_drive_leaves_other_drives_alone():
    for lines, code in (([], b.BUSY_EXIT),
                        ([b.DRIVE_ACCEPTED + '\n', "10:00:09 stop {'reason': 'goal_reached'}\n"], 0)):
        control = b.DriveControl(Mock(return_value=True), disable=Mock())
        job, _ = run_script(control, 'A', lines, code)
        assert control.shutdown() and job.cancelled.is_set()
        control.stop.assert_not_called()
        control.disable.assert_not_called()


def test_stop_reason_is_read_with_either_quote():
    for reason in ('goal_reached', "goal_reached (stop: can't call)"):
        assert b.parse_drive_line('10:00:09 stop ' + str(dict(reason=reason, counts={}))) == ('stop', reason)


def test_end_signals_never_interrupt_a_stop_being_started():
    end, before = b.EndSignal(), {n: signal.getsignal(n) for n in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP)}
    signals = Mock(side_effect=lambda: [signal.raise_signal(n) for n in (signal.SIGINT, signal.SIGTERM, signal.SIGINT)])
    control = b.DriveControl(Mock(return_value=True), disable=signals)
    job, _ = control.reserve('A')
    control.start(job, lambda: Mock(poll=Mock(return_value=0)))
    try:
        end.listen()
        assert control.cancel_own()                # 모터 끄기를 보내는 중에 신호가 옴
        control.shutdown()
    finally:
        for number, handler in before.items():
            signal.signal(number, handler)
    assert end.received and not control.stopping
    control.stop.assert_called_once()


def test_nohup_keeps_the_bridge_when_the_window_closes():
    before = {n: signal.getsignal(n) for n in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP)}
    try:
        for given, kept in ((signal.SIG_IGN, True), (signal.SIG_DFL, False)):
            signal.signal(signal.SIGHUP, given)
            b.EndSignal().listen()
            assert (signal.getsignal(signal.SIGHUP) == signal.SIG_IGN) is kept
    finally:
        for number, handler in before.items():
            signal.signal(number, handler)


def test_progress_lines_match_the_drive_script():
    script = (b.PROJECT / 'nano_drive.sh').read_text()
    for line in (b.DRIVE_ACCEPTED, b.DRIVE_STOPPED):
        assert 'show("%s")' % line in script


def test_arrow_keys_wait_while_motors_were_enabled_elsewhere():
    now = 0.
    control = b.DriveControl(Mock(), lambda: now)
    assert control.teleop_block_reason() is None
    control.status(True)
    assert '다른 곳' in control.teleop_block_reason()
    assert control.teleop_block_reason(driving=True) is None       # 이 브리지의 방향키가 켠 모터
    control.status(False)
    assert control.teleop_block_reason() is None
    control.status(True)
    now = 60.
    assert '다른 곳' in control.teleop_block_reason()              # 상태가 끊겨도 마지막에 켜져 있었으면 막음
    control.status(None)
    assert '다른 곳' in control.teleop_block_reason()              # 켜졌는지 적히지 않은 상태가 와도 막음


def test_blocked_receiver_never_holds_the_sender_and_gets_disconnected():
    near, far = b.socket.socketpair()
    out = b.Sender(near, limit=3)
    out.send(b'a')
    out.send(b'b')
    assert far.recv(1) + far.recv(1) == b'ab'
    began = b.time.monotonic()
    for _ in range(6):
        out.send(b'x' * 1000000)
    assert b.time.monotonic() - began < .5
    far.settimeout(2.)
    while far.recv(1 << 20):       # 밀리면 연결이 끊겨 끝까지 읽힘
        pass
    out.send(b'c')
    near.close()
    far.close()


def test_only_own_drive_stops_after_five_seconds_without_server():
    now = 0.
    control = b.DriveControl(Mock(return_value=True), lambda: now, disable=Mock())
    link = b.ServerLink(control, lambda: now)
    control.status(True)                       # 다른 PC나 터미널에서 시작한 주행
    for now in (0., 5., 60.):
        assert not link.tick(False)
    control.stop.assert_not_called()
    control.disable.assert_not_called()
    link.tick(True)
    for goal in ('A', None):                   # 목표 주행과 비켜 주기
        job, _ = control.reserve(goal)
        control.start(job, lambda: Mock(**{'poll.return_value': 0}))
        start = now
        for now in (start + 1., start + 5.9):
            assert not link.tick(False) and not job.cancelled.is_set()
        now = start + 6.
        assert link.tick(False) and job.cancelled.is_set() and not link.tick(False)
        wait_for_stop(control)
        control.finish(job)
        link.tick(True)
    assert control.stop.call_count == 2


def test_server_back_within_five_seconds_keeps_the_drive():
    now = 0.
    control = b.DriveControl(Mock(), lambda: now, disable=Mock())
    link = b.ServerLink(control, lambda: now)
    job = started_drive(control)
    for now, connected in ((0., False), (4.9, False), (4.95, True), (5., False), (9.9, False), (10., True)):
        assert not link.tick(connected)
    assert not job.cancelled.is_set()
    control.stop.assert_not_called()


def test_waiting_drive_is_dropped_without_stop_when_server_is_gone():
    control = b.DriveControl(Mock(), disable=Mock())
    job, _ = control.reserve('A')
    assert control.cancel_own() and job.cancelled.is_set() and not control.cancel_own()
    assert control.start(job, Mock()) is None
    control.stop.assert_not_called()
    control.disable.assert_not_called()


def test_ssh_probe_uses_only_a_connection_check():
    with patch.object(b.subprocess, 'run', side_effect=[SimpleNamespace(returncode=255),
                                                       SimpleNamespace(returncode=0)]) as run:
        assert not b.ssh_available() and b.ssh_available()
        assert all(call.args[0][-1] == 'true' for call in run.call_args_list)


def test_school_map_and_startup_checks():
    assert b.DEFAULT_MAP == b.PROJECT.parent / 'maps/old_map.yaml'
    assert b.DEFAULT_MAP.is_file() and b.DEFAULT_MAP.with_suffix('.pgm').is_file()
    with patch.dict(b.os.environ, ROS_DISTRO='jazzy', ROS_VERSION='2'), \
            patch.object(b.importlib, 'import_module') as load, patch.object(b.shutil, 'which', return_value='ssh'):
        assert b.startup_errors(9090, 8081, b.DEFAULT_MAP) == []
        assert {'cv2', 'numpy', 'yaml', 'rclpy', 'std_srvs.srv', 'nano_autonomy'} <= {
            call.args[0] for call in load.call_args_list}
        assert b.startup_errors(9010, 8082, '') == []
        for ports in ((0, 8081), (9090, 65536), (9090, 9090)):
            assert b.startup_errors(*ports, '')


def test_startup_lists_missing_requirements_and_map():
    def load(name):
        if name in ('cv2', 'yaml', 'rclpy'):
            raise ImportError(name)
    with patch.dict(b.os.environ, ROS_DISTRO='humble'), patch.object(b.importlib, 'import_module', load), \
            patch.object(b.shutil, 'which', return_value=None):
        errors = '\n'.join(b.startup_errors(9090, 8081, b.PROJECT / 'missing.yaml'))
        for text in ('ROS 2 Jazzy', 'cv2', 'rclpy', 'yaml', 'SSH', 'missing.yaml', '--map-yaml'):
            assert text in errors


def test_port_conflicts_report_port_and_release_sockets():
    for port in (9090, 8081):
        with patch.object(b.socket, 'socket') as ws, patch.object(b, 'ThreadingHTTPServer') as video:
            target = ws.return_value.bind if port == 9090 else video.return_value.server_bind
            target.side_effect = OSError('사용 중')
            try:
                b.open_ports(9090, 8081, Mock())
                raise AssertionError('포트 충돌을 놓쳤습니다')
            except SystemExit as error:
                assert str(port) in str(error) and '포트' in str(error)
            ws.return_value.close.assert_called_once()
            if port == 8081:
                video.return_value.server_close.assert_called_once()
