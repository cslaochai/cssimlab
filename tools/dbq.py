import sys, pymysql, json

CONN = dict(host="192.168.88.132", port=3306, user="xz_feng", password="Feng123456!",
            database="hn_biz_his", charset="utf8mb4", connect_timeout=5, read_timeout=30)

def q(sql, n=50):
    conn = pymysql.connect(**CONN)
    try:
        with conn.cursor(pymysql.cursors.DictCursor) as c:
            c.execute(sql)
            rows = c.fetchall()
            for r in rows[:n]:
                print(json.dumps(r, ensure_ascii=False, default=str))
            if len(rows) > n:
                print(f"... total {len(rows)} rows")
    finally:
        conn.close()

if __name__ == "__main__":
    q(sys.argv[1], int(sys.argv[2]) if len(sys.argv) > 2 else 50)
