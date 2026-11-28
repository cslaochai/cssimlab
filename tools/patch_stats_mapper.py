import re, pathlib, sys

src = pathlib.Path(r'E:\work_source\his_cslk\cslk\source\back_end\his-ms-medicaltech\src\main\java\com\his\medicaltech\mapper\StatsMapper.java')
dst = pathlib.Path(r'E:\work_source\his_cslk\cssimlab\tools\patched-src\com\his\medicaltech\mapper\StatsMapper.java')
dst.parent.mkdir(parents=True, exist_ok=True)
text = src.read_text(encoding='utf-8')

pairs = {
    'bed_status <> 0': 'bed_status &lt;&gt; 0',
    'bill_status <> 4': 'bill_status &lt;&gt; 4',
    'txn_time <=': 'txn_time &lt;=',
    'dispensing_time <=': 'dispensing_time &lt;=',
    'bill_time <=': 'bill_time &lt;=',
}
for a, b in pairs.items():
    text = text.replace(a, b)
dst.write_text(text, encoding='utf-8')
print('patched', dst)
