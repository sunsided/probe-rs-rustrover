#!/usr/bin/env python3
"""A stand-in for `defmt-print -e <elf>`: prints one log line, in defmt-print's format, per chunk of frames on stdin."""
import sys

elf = sys.argv[sys.argv.index("-e") + 1]
while True:
    data = sys.stdin.buffer.read1(4096)
    if not data:
        break
    print("0.000001 INFO  decoded %d bytes with %s" % (len(data), elf), flush=True)
