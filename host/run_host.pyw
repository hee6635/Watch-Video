"""더블클릭(또는 자동 실행)용 런처. 콘솔 창 없이 트레이로 실행됩니다."""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from remote_host.__main__ import main  # noqa: E402

main()
