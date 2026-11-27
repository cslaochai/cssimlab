import pymysql, re, sys

CONN = dict(host="192.168.88.132", port=3306, user="xz_feng", password="Feng123456!",
            database="hn_biz_his", charset="utf8mb4", autocommit=False)

sql_path, *rest = sys.argv[1:]
text = open(sql_path, encoding="utf-8-sig").read()
stmts = [s.strip() for s in re.split(r";\s*(?:\n|$)", text)]
stmts = [s for s in stmts if s and not all(ln.strip().startswith("--") or not ln.strip() for ln in s.splitlines())]

conn = pymysql.connect(**CONN)
try:
    with conn.cursor() as c:
        for s in stmts:
            print(">>>", " ".join(s.split())[:160])
            c.execute(s)
            print("    affected:", c.rowcount)
    conn.commit()
    print("COMMITTED")
except Exception as e:
    conn.rollback()
    print("ROLLED BACK:", e)
finally:
    conn.close()
