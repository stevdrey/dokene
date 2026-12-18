// ABOUTME: Offline double of the OpenAI Responses API for the certification stack (issue 564), one loopback port per
// ABOUTME: backend. Copy of docs/verification/issue-121-evidence/scripts/Stub.java, the frozen evidence record.
import com.sun.net.httpserver.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

/** QA fault-injection stub of the OpenAI Responses API (suite #121). Controlled through files in /stub. NOT live-model evidence.
 *  Only the synthetic key of scripts/lib/provider-test-double.sh is accepted (issue 329), fixed here on purpose so no
 *  setting can make the stub accept another key: a request with any other Authorization header gets 401, is logged as
 *  credential=unexpected without its value, and its body is not stored.
 *  Each backend instance has a port of its own (18081 for A, 18091 for B), and every log line ends with the instance
 *  whose port the request came in on. */
public class AiDouble {
  static final Path DIR = Paths.get(System.getenv().getOrDefault("STUB_DIR", "/stub"));
  static final String EXPECTED_AUTH = "Bearer sk-dokene-test-double-not-a-real-key";
  static String read(String n, String d) { try { return Files.readString(DIR.resolve(n), StandardCharsets.UTF_8).strip(); } catch (Exception e) { return d; } }
  static final AtomicInteger seq = new AtomicInteger();
  public static void main(String[] a) throws Exception {
    listen(18081, "a"); listen(18091, "b");
    System.out.println("AiDouble listening 127.0.0.1:18081 (a) and 127.0.0.1:18091 (b)");
  }
  static void listen(int port, String instance) throws Exception {
    HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
    s.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
    s.createContext("/", ex -> {
      byte[] in = ex.getRequestBody().readAllBytes();
      String body = new String(in, StandardCharsets.UTF_8);
      String kind = body.contains("follow_up_message_draft") ? "draft" : "rec";
      int n = seq.incrementAndGet();
      if (!EXPECTED_AUTH.equals(ex.getRequestHeaders().getFirst("Authorization"))) {
        Files.writeString(DIR.resolve("requests.log"), Instant.now() + " #" + n + " " + ex.getRequestMethod() + " " + ex.getRequestURI() + " kind=" + kind + " credential=unexpected instance=" + instance + "\n",
            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        byte[] b = "{\"error\":{\"message\":\"stub accepts only the synthetic test key\",\"type\":\"invalid_request_error\"}}".getBytes(); ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(401, b.length); ex.getResponseBody().write(b); ex.close(); return; }
      Files.writeString(DIR.resolve("requests.log"), Instant.now() + " #" + n + " " + ex.getRequestMethod() + " " + ex.getRequestURI() + " kind=" + kind + " bytes=" + in.length + " instance=" + instance + "\n",
          StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      Files.writeString(DIR.resolve("last-" + kind + ".json"), body);
      try { long d = Long.parseLong(read("delay-" + kind + ".ms", read("delay.ms", "0"))); if (d > 0) Thread.sleep(d); } catch (Exception e) { }
      String fail = read("fail", "");
      if (!fail.isEmpty()) { // "STATUS:COUNT"
        String[] p = fail.split(":", 3); int left = Integer.parseInt(p[1]);
        if (left > 0) { Files.writeString(DIR.resolve("fail"), p[0] + ":" + (left - 1) + (p.length > 2 ? ":" + p[2] : ""));
          if (p.length > 2 && p[2].contains("=")) { String[] h = p[2].split("=", 2); ex.getResponseHeaders().add(h[0], h[1]); }
          byte[] b = "{\"error\":{\"message\":\"stub failure\",\"type\":\"server_error\"}}".getBytes(); ex.getResponseHeaders().add("Content-Type", "application/json");
          ex.sendResponseHeaders(Integer.parseInt(p[0]), b.length); ex.getResponseBody().write(b); ex.close(); return; } }
      try { long d2 = Long.parseLong(read("delay-ok.ms", "0")); if (d2 > 0) Thread.sleep(d2); } catch (Exception e) { }
      String text = read(kind + ".json", "{}");
      if (text.startsWith("REFUSAL")) { String ro = "{\"id\":\"resp_stub" + n + "\",\"object\":\"response\",\"created_at\":1700000000,\"status\":\"completed\",\"model\":\"stub\",\"output\":[{\"type\":\"message\",\"id\":\"msg_stub" + n + "\",\"status\":\"completed\",\"role\":\"assistant\",\"content\":[{\"type\":\"refusal\",\"refusal\":\"No puedo ayudar con eso.\"}]}],\"parallel_tool_calls\":false,\"tool_choice\":\"auto\",\"tools\":[],\"usage\":{\"input_tokens\":1,\"output_tokens\":1,\"total_tokens\":2,\"input_tokens_details\":{\"cached_tokens\":0},\"output_tokens_details\":{\"reasoning_tokens\":0}}}"; byte[] rb = ro.getBytes(StandardCharsets.UTF_8); ex.getResponseHeaders().add("Content-Type", "application/json"); ex.sendResponseHeaders(200, rb.length); ex.getResponseBody().write(rb); ex.close(); return; }
      String esc = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
      String out = "{\"id\":\"resp_stub" + n + "\",\"object\":\"response\",\"created_at\":1700000000,\"status\":\"completed\",\"model\":\"stub\",\"output\":[{\"type\":\"message\",\"id\":\"msg_stub" + n + "\",\"status\":\"completed\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"" + esc + "\",\"annotations\":[]}]}],\"parallel_tool_calls\":false,\"tool_choice\":\"auto\",\"tools\":[],\"usage\":{\"input_tokens\":1,\"output_tokens\":1,\"total_tokens\":2,\"input_tokens_details\":{\"cached_tokens\":0},\"output_tokens_details\":{\"reasoning_tokens\":0}}}";
      byte[] b = out.getBytes(StandardCharsets.UTF_8); ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, b.length); ex.getResponseBody().write(b); ex.close();
    });
    s.start();
  }
}
