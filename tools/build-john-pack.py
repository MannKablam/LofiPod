#!/usr/bin/env python3
"""
Shim: the John pack is now built by tools/build-gospel-pack.py (which also
builds Matthew). Same arguments as before:

    py tools/build-john-pack.py [CATALOG_JSON] [OUTPUT_KABOD]
"""
import os
import runpy
import sys

sys.argv = [sys.argv[0], "john", *sys.argv[1:]]
runpy.run_path(os.path.join(os.path.dirname(os.path.abspath(__file__)), "build-gospel-pack.py"),
               run_name="__main__")
