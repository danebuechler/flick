import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import os

# Never launch real apps (image viewer, browser, file manager) from the test suite.
os.environ["FLICKD_OPEN"] = "0"
