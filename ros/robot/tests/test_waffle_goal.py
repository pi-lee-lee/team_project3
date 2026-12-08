"""Jazzy 환경에서 python3로 실행. ROS 노드나 하드웨어를 시작하지 않는다."""
import json
import math
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, patch

from nav_msgs.msg import OccupancyGrid
from rclpy.time import Time
from std_msgs.msg import String

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'src'))
import nav2_goal_bridge as bridge


class WaffleMapGoalTest(unittest.TestCase):
    def setUp(self):
        self.profile = patch.object(bridge, 'PHYSICAL', True)
        self.profile.start()
        self.addCleanup(self.profile.stop)
        launcher = patch.object(bridge, 'MOCK_RESPONSE', False)
        launcher.start()
        self.addCleanup(launcher.stop)
        self.b = Mock(spec=bridge.Bridge)
        self.b.goal = None
        self.b.get_clock.return_value.now.return_value = Time()
        self.b.nav, self.b.planner = Mock(), Mock()
        self.b.planner.server_is_ready.return_value = False
        self.b.nav.server_is_ready.return_value = True
        self.b.current_map_tf.return_value = object()
        grid = OccupancyGrid()
        grid.info.width, grid.info.height = 3, 2
        grid.info.resolution = 0.05
        grid.info.origin.position.x, grid.info.origin.position.y = -3.94, -1.06
        grid.data = [0, -1, 100, 100, 100, 0]
        self.b.map_msg = grid
        for name in ('on_goal', 'on_mock_response_goal', 'accept_goal', 'physical_goal_error', 'start_nav', 'pose'):
            setattr(self.b, name, getattr(bridge.Bridge, name).__get__(self.b))

    def send(self, x, y, goal_id='manual-1', *, mock_response=False):
        msg = String(data=json.dumps({'goalId': goal_id, 'x': x, 'y': y, 'yaw': 0.8}))
        if mock_response:
            self.b.on_mock_response_goal(msg)
        else:
            self.b.on_goal(msg)

    def test_click_top_right_cell_sends_map_pose(self):
        self.send(-3.815, -0.985)
        action = self.b.nav.send_goal_async.call_args.args[0]
        self.assertEqual(action.pose.header.frame_id, 'map')
        self.assertAlmostEqual(action.pose.pose.position.x, -3.815)
        self.assertAlmostEqual(action.pose.pose.position.y, -0.985)
        self.assertAlmostEqual(action.pose.pose.orientation.z, math.sin(0.4))

    def test_rejects_unknown_wall_outside_and_missing_localization(self):
        for x in (-3.865, -3.815, -3.941):
            self.send(x, -1.035)
        self.b.current_map_tf.return_value = None
        self.send(-3.915, -1.035)
        self.b.nav.send_goal_async.assert_not_called()
        self.assertEqual(self.b.report.call_count, 4)
        for call in self.b.report.call_args_list:
            self.assertEqual(call.args[1:3], ('ABORTED', 'PREFLIGHT_FAILED'))

    def test_inspection_goal_uses_same_map_validation_and_yaw(self):
        self.send(-3.865, -1.035, '42-1')
        self.b.nav.send_goal_async.assert_not_called()
        self.send(-3.815, -0.985, '42-1')
        action = self.b.nav.send_goal_async.call_args.args[0]
        self.assertEqual(action.pose.header.frame_id, 'map')
        self.assertAlmostEqual(action.pose.pose.orientation.z, math.sin(0.4))

    @patch.object(bridge, 'MOCK_RESPONSE', True)
    def test_mock_response_goal_on_free_cell_sends_map_pose(self):
        self.send(-3.815, -0.985, '42-r1', mock_response=True)
        action = self.b.nav.send_goal_async.call_args.args[0]
        self.assertEqual(action.pose.header.frame_id, 'map')
        self.assertAlmostEqual(action.pose.pose.position.x, -3.815)
        self.assertAlmostEqual(action.pose.pose.position.y, -0.985)
        self.assertAlmostEqual(action.pose.pose.orientation.z, math.sin(0.4))
        self.assertAlmostEqual(action.pose.pose.orientation.w, math.cos(0.4))

    @patch.object(bridge, 'MOCK_RESPONSE', True)
    def test_mock_response_goals_reject_unknown_and_wall(self):
        for x in (-3.865, -3.815):
            self.send(x, -1.035, '42-r1', mock_response=True)
        self.b.nav.send_goal_async.assert_not_called()
        self.assertEqual(self.b.report.call_count, 2)
        for call in self.b.report.call_args_list:
            self.assertEqual(call.args[1:3], ('ABORTED', 'PREFLIGHT_FAILED'))

    @patch.object(bridge, 'MOCK_RESPONSE', True)
    def test_mock_response_channel_rejects_other_goal_formats(self):
        for goal_id in ('42-b1', '42-x1', 'abc', 'manual-3', '42-1'):
            self.send(-3.815, -0.985, goal_id, mock_response=True)
        self.b.nav.send_goal_async.assert_not_called()
        self.assertEqual(self.b.report.call_count, 5)
        for call in self.b.report.call_args_list:
            self.assertEqual(call.args[1:3], ('ABORTED', 'PREFLIGHT_FAILED'))

    @patch.object(bridge, 'MOCK_RESPONSE', True)
    def test_standard_channel_rejects_response_goal(self):
        self.send(-3.815, -0.985, '42-r1')
        self.b.nav.send_goal_async.assert_not_called()
        self.assertEqual(self.b.report.call_args.args[1:3], ('ABORTED', 'PREFLIGHT_FAILED'))

    def test_mock_response_goal_is_rejected_when_launcher_is_off(self):
        self.send(-3.815, -0.985, '42-r1', mock_response=True)
        self.b.nav.send_goal_async.assert_not_called()
        self.assertEqual(self.b.report.call_args.args[1:3], ('ABORTED', 'PREFLIGHT_FAILED'))

    def test_initial_map_fallback_preserves_topic_priority(self):
        grid = self.b.map_msg
        grid.header.frame_id = 'map'
        for topic_arrives in (False, True):
            with self.subTest(topic_arrives=topic_arrives):
                self.b.map_msg = self.b.map_request = self.b.diag = None
                self.b.map_client = Mock()
                self.b.map_retry_at = 0.0
                bridge.Bridge.fetch_initial_map(self.b)
                future = self.b.map_request
                future.done.return_value = False
                bridge.Bridge.fetch_initial_map(self.b)
                self.b.map_client.call_async.assert_called_once()
                future.result.return_value.map = grid
                future.done.return_value = True
                topic_map = OccupancyGrid()
                if topic_arrives:
                    bridge.Bridge.on_map(self.b, topic_map)
                bridge.Bridge.fetch_initial_map(self.b)
                self.assertIs(self.b.map_msg, topic_map if topic_arrives else grid)
                self.assertIsNone(self.b.map_request)
                self.assertEqual(self.b.publish_map.call_count, 0 if topic_arrives else 1)
                self.b.publish_map.reset_mock()

    def test_physical_scan_retries_without_blocking_tf(self):
        self.b.pending_scan = None
        self.b.tf_buffer = Mock()
        self.b.retry_scan = bridge.Bridge.retry_scan.__get__(self.b)
        scan = bridge.LaserScan()
        scan.header.frame_id = 'laser'
        bridge.Bridge.on_scan(self.b, scan)
        self.b.tf_buffer.lookup_transform.side_effect = [LookupError(), 'transform']
        self.b.retry_scan()
        self.b.project_scan.assert_not_called()
        self.b.retry_scan()
        self.b.project_scan.assert_called_once_with(scan, 'transform')
        for call in self.b.tf_buffer.lookup_transform.call_args_list:
            self.assertEqual(len(call.args), 3)
            self.assertFalse(call.kwargs)

    def test_cancel_before_action_acceptance(self):
        self.send(-3.815, -0.985)
        pending = self.b.goal
        bridge.Bridge.on_cancel(self.b, String(data='{"goalId":"manual-1"}'))
        handle = Mock(accepted=True)
        future = Mock()
        future.result.return_value = handle
        bridge.Bridge.on_accepted(self.b, future, pending)
        handle.cancel_goal_async.assert_called_once()
        self.assertNotIn('ACTIVE', [call.args[1] for call in self.b.report.call_args_list])


if __name__ == '__main__':
    unittest.main()
