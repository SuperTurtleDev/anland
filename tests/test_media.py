"""Exercise audio/camera policy and native camera regrouping without Android hardware."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
AWL = ROOT / 'app/libawl/src/main'
JAVA = AWL / 'java/com/anlandnext/awl'


class MediaTest(unittest.TestCase):
    def test_policy(self):
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(['javac', '-d', tmp, JAVA / 'PlaybackPolicy.java', JAVA / 'CameraPolicy.java',
                            ROOT / 'tests/MediaPolicyTest.java'], check=True)
            subprocess.run(['java', '-ea', '-cp', tmp, 'com.anlandnext.awl.MediaPolicyTest'], check=True)

    def native(self, compiler, standard, name):
        with tempfile.TemporaryDirectory() as tmp:
            binary = Path(tmp) / 'test'
            subprocess.run([compiler, '-std=' + standard, '-Wall', '-Wextra', '-Werror',
                            '-fsanitize=' + os.environ.get('AWL_SANITIZERS', 'address,undefined'),
                            '-I', ROOT / 'include', '-I', AWL / 'cpp', ROOT / 'tests' / name, '-o', binary],
                           check=True)
            subprocess.run([binary], check=True, timeout=10)

    def test_group(self):
        self.native('c++', 'c++17', 'awl_camera_group_test.cpp')

    def test_shm(self):
        self.native('cc', 'c11', 'awl_camera_shm_test.c')


if __name__ == '__main__':
    unittest.main()
