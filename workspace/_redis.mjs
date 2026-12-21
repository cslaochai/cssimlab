import net from "net"
let buf = ""
const sock = net.connect(6379, "192.168.88.132")
const cmds = [["AUTH", "123456"], ["GET", "his:perm:role:10055"], ["GET", "his:perm:role:10041"], ["KEYS", "his:*user*"]]
sock.setEncoding("utf8")
sock.on("connect", () => {
  for (const c of cmds) sock.write("*" + c.length + "\r\n" + c.map(x => "$" + Buffer.byteLength(x) + "\r\n" + x + "\r\n").join(""))
  setTimeout(() => { console.log(buf); sock.end() }, 1500)
})
sock.on("data", d => buf += d)
