import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * 演示用的极简目标服务器（零依赖，只用 JDK）。
 *
 * 作用：在现场演示里扮演"被代理访问的目标网站"，避免依赖外网。
 * 它在 127.0.0.1:9000 上监听，收到任何 GET 就返回 200 和一个小页面，
 * 页面上会打印收到的请求行 —— 代理转发时使用绝对 URI 形式
 * （GET http://127.0.0.1:9000/ HTTP/1.1），所以屏幕上能直接看到"这是经代理转发过来的请求"。
 *
 * 运行：java -cp 演示\build DemoBackend 9000
 */
public final class DemoBackend {

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 9000;
        try (ServerSocket serverSocket = new ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"))) {
            System.out.println("[demo-backend] listening on 127.0.0.1:" + port);
            while (true) {
                Socket socket = serverSocket.accept();
                Thread worker = new Thread(() -> handle(socket), "demo-backend-worker");
                worker.setDaemon(true);
                worker.start();
            }
        }
    }

    private static void handle(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(5000);
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            String requestLine = in.readLine();
            if (requestLine == null) return;

            String body = "<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
                    + "<title>演示目标服务器</title></head>"
                    + "<body style=\"font-family:'Microsoft YaHei',sans-serif;padding:36px;line-height:1.7\">"
                    + "<h1 style=\"margin:0 0 8px\">请求已到达目标服务器</h1>"
                    + "<p style=\"color:#555\">你看到这个页面，说明代理已经成功把请求转发过来了。</p>"
                    + "<p style=\"background:#f2f4f7;padding:12px 16px;border-radius:8px;"
                    + "font-family:Consolas,monospace;font-size:15px\">"
                    + "收到的请求行：" + escape(requestLine) + "</p>"
                    + "</body></html>";

            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            OutputStream out = s.getOutputStream();
            String head = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/html; charset=utf-8\r\n"
                    + "Content-Length: " + bytes.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.UTF_8));
            out.write(bytes);
            out.flush();
        } catch (IOException ignored) {
            // 演示环境：连接异常直接丢弃，不打断常驻进程
        }
    }

    private static String escape(String s) {
        return s.replace("<", "&lt;").replace(">", "&gt;").replace("&", "&amp;");
    }
}
