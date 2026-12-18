"""Jazzy Waffle Pi에서 old_map과 웹 주행·점검을 시작한다."""
from pathlib import Path
import sys

from ament_index_python.packages import get_package_share_directory
from launch import LaunchDescription
from launch.actions import DeclareLaunchArgument, ExecuteProcess, IncludeLaunchDescription, SetEnvironmentVariable
from launch.conditions import IfCondition, LaunchConfigurationEquals
from launch.launch_description_sources import PythonLaunchDescriptionSource
from launch.substitutions import LaunchConfiguration
from launch_ros.actions import Node
from nav2_common.launch import RewrittenYaml


def default_usb_port():
    # 아두이노 등 다른 USB 장치가 ttyACM0 을 차지해도 바퀴 제어판(OpenCR)을 열도록 고유 주소를 먼저 쓴다.
    by_id = sorted(Path('/dev/serial/by-id').glob('usb-ROBOTIS_OpenCR*'))
    return str(by_id[0]) if by_id else '/dev/ttyACM0'


def generate_launch_description():
    src = Path(__file__).resolve().parent
    config = src / 'config'
    maps = src.parent.parent / 'maps'
    nav2 = Path(get_package_share_directory('nav2_bringup'))
    tb3 = Path(get_package_share_directory('turtlebot3_bringup'))
    # Nav2 bringup이 map 인수로 map_server의 yaml_filename을 설정한다.
    params = RewrittenYaml(
        source_file=str(config / 'nav2_params.yaml'),
        param_rewrites={'default_nav_to_pose_bt_xml': str(config / 'navigate_fixed_plan.xml')},
        root_key=None, convert_types=True,
    )
    return LaunchDescription([
        DeclareLaunchArgument('start_base', default_value='true',
                              description='이미 robot.launch.py가 실행 중이면 false'),
        DeclareLaunchArgument('start_camera', default_value='true',
                              description='IMX219 카메라 노드를 건너뛰려면 false'),
        DeclareLaunchArgument('camera_setup',
                              default_value=str(Path.home() / 'camera_jazzy_ws/install/setup.bash'),
                              description='Pi의 camera_ros 작업공간 setup.bash'),
        DeclareLaunchArgument('camera_jpeg_quality', default_value='40',
                              description='카메라가 압축 영상(/camera/image_raw/compressed)을 만들 때 JPEG 화질. '
                                          '관제 영상이 이 압축 영상을 그대로 받으므로 느린 Wi-Fi 에서는 낮춘다'
                                          '(95: 한 장 약 88KB, 40: 약 15KB). 점검 사진은 서버가 원본에서 고화질로 따로 받는다'),
        DeclareLaunchArgument('start_video', default_value=LaunchConfiguration('start_camera'),
                              description='영상 서버를 별도로 켜거나 끌 때 지정'),
        DeclareLaunchArgument('launcher', default_value='arduino', choices=['none', 'arduino'],
                              description='arduino: 아두이노 투척 기구(arduino_launcher.py)를 켜고 화재 출동 목표를 받는다, '
                                          'none: 기구 없음(출동 목표도 거절)'),
        DeclareLaunchArgument('usb_port', default_value=default_usb_port(),
                              description='바퀴 제어판(OpenCR) 포트. 기본은 /dev/serial/by-id 의 OpenCR, 없으면 /dev/ttyACM0'),
        SetEnvironmentVariable('TURTLEBOT3_MODEL', 'waffle_pi'),
        IncludeLaunchDescription(
            PythonLaunchDescriptionSource(str(tb3 / 'launch' / 'robot.launch.py')),
            launch_arguments={'usb_port': LaunchConfiguration('usb_port')}.items(),
            condition=IfCondition(LaunchConfiguration('start_base'))),
        IncludeLaunchDescription(
            PythonLaunchDescriptionSource(str(nav2 / 'launch' / 'bringup_launch.py')),
            launch_arguments={'map': str(maps / 'old_map.yaml'),
                              'params_file': params, 'use_sim_time': 'false',
                              'slam': 'False', 'autostart': 'true'}.items()),
        ExecuteProcess(cmd=[sys.executable, str(src / 'nav2_goal_bridge.py')],
                       additional_env={'ROBOT_PLATFORM': 'waffle_pi_jazzy',
                                       'WAFFLE_LAUNCHER': LaunchConfiguration('launcher')}, output='screen'),
        ExecuteProcess(cmd=[sys.executable, str(src / 'cmd_vel_watchdog.py')], output='screen'),
        ExecuteProcess(cmd=[sys.executable, str(src / 'arduino_launcher.py')],
                       condition=LaunchConfigurationEquals('launcher', 'arduino'), output='screen'),
        Node(package='rosbridge_server', executable='rosbridge_websocket', output='screen',
             parameters=[{'port': 9090}]),
        Node(package='rosapi', executable='rosapi_node', output='screen'),
        ExecuteProcess(
            # libcamera 오버레이는 카메라 프로세스에만 적용한다.
            cmd=['bash', '-c', 'source "$1" && shift && exec ros2 run camera_ros camera_node "$@"',
                 'waffle-camera', LaunchConfiguration('camera_setup'),
                 '--ros-args', '-p', 'format:=BGR888', '-p', 'width:=640', '-p', 'height:=480',
                 '-p', ['jpeg_quality:=', LaunchConfiguration('camera_jpeg_quality')]],
            condition=IfCondition(LaunchConfiguration('start_camera')), output='screen'),
        # 패키지가 없을 때 영상 서버 프로세스만 종료되고 주행 launch는 계속한다.
        ExecuteProcess(
            cmd=['ros2', 'run', 'web_video_server', 'web_video_server', '--ros-args', '-p', 'port:=8080'],
            name='web_video_server', condition=IfCondition(LaunchConfiguration('start_video')), output='screen'),
    ])
