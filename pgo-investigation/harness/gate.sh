#!/bin/bash
# wait until 1-min load < 2.5 (max 5 min)
for i in $(seq 1 60); do l=$(cut -d' ' -f1 /proc/loadavg); awk -v l=$l 'BEGIN{exit !(l<2.5)}' && exit 0; sleep 5; done; exit 0
