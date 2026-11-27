import io

p = r"E:\work_source\his_cslk\cssimlab\source\back_end\simlab-web\src\main\resources\application.yml"
text = io.open(p, encoding="utf-8").read()
depts = io.open(r"E:\work_source\his_cslk\cssimlab\tools\journey-depts.yml", encoding="utf-8").read().rstrip()

start = text.index("    depts:\n")
end = text.index("    drug-id:")
text = text[:start] + "    depts:\n" + depts + "\n\n" + text[end:]
io.open(p, "w", encoding="utf-8", newline="\n").write(text)
print("ok")
