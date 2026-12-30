// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A stand-in Proxmox VE server for the tests, served over TLS with a throwaway test certificate:
 * the API token check, the paths and parameters of {@link PveSpec} (answered as Proxmox's schema
 * would), a few guests, storage and snapshots, and tasks that run for a few looks before they end.
 * It can also go wrong the ways a real server and network do: refuse a privilege, answer an error
 * with Proxmox's message, drop the connection (before or after doing what was asked), go silent, or
 * present another certificate. The real Proxmox is never called.
 */
final class FakePve implements AutoCloseable {
  static final String TOKEN_ID = "modcron@pve!flows";
  static final String SECRET = "11111111-2222-3333-4444-555555555555";
  static final JsonNodeFactory F = JsonNodeFactory.instance;
  static final JsonMapper JSON = JsonMapper.builder().build();

  /** One request as it arrived. */
  record Seen(String method, String path, Map<String, String> query, Map<String, String> form, String auth) {
    String param(String name) {
      return form.containsKey(name) ? form.get(name) : query.get(name);
    }
  }

  /** What a fault does to the next matching request. */
  static final class Fault {
    final int status;
    final String body;
    final boolean drop;
    final boolean afterDoing;
    final boolean silent;

    private Fault(int status, String body, boolean drop, boolean afterDoing, boolean silent) {
      this.status = status;
      this.body = body;
      this.drop = drop;
      this.afterDoing = afterDoing;
      this.silent = silent;
    }

    /** An error answer with this body. */
    static Fault reply(int status, String body) {
      return new Fault(status, body, false, false, false);
    }

    /** Closes the connection without answering, before doing anything. */
    static Fault drop() {
      return new Fault(0, null, true, false, false);
    }

    /** Does what was asked, then closes the connection without answering. */
    static Fault dropAfterDoing() {
      return new Fault(0, null, true, true, false);
    }

    /** Takes the request and never answers. */
    static Fault silent() {
      return new Fault(0, null, false, false, true);
    }
  }

  /** A guest. */
  static final class Guest {
    final long vmid;
    final String node;
    final String type;
    final String name;
    String status;
    final String tags;

    Guest(long vmid, String node, String type, String name, String status, String tags) {
      this.vmid = vmid;
      this.node = node;
      this.type = type;
      this.name = name;
      this.status = status;
      this.tags = tags;
    }
  }

  private record Snap(String name, String description, long time, boolean vmstate) {}

  private static final class Task {
    final String node;
    final String exit;
    final AtomicInteger looksLeft;

    Task(String node, String exit, int looks) {
      this.node = node;
      this.exit = exit;
      this.looksLeft = new AtomicInteger(looks);
    }
  }

  private HttpsServer server;
  private TestCert cert;
  final List<Seen> seen = new CopyOnWriteArrayList<>();
  final Map<Long, Guest> guests = new ConcurrentHashMap<>();
  private final Map<Long, List<Snap>> snaps = new ConcurrentHashMap<>();
  private final Map<String, Task> tasks = new ConcurrentHashMap<>();
  private final Deque<Object[]> faults = new ArrayDeque<>();
  private final Set<String> denied = new HashSet<>();
  private final AtomicInteger counter = new AtomicInteger(0x1000);
  private final CountDownLatch release = new CountDownLatch(1);
  private volatile int taskLooks = 2;
  private volatile String nextExit = "OK";
  private volatile int bulk;
  /** Whether a request got as far as being read, for tests of what was never sent. */
  final AtomicInteger requests = new AtomicInteger();

  FakePve(TestCert cert) throws IOException {
    this.cert = cert;
    listen(0);
    add(new Guest(100, "pve1", "qemu", "web1", "running", "prod;web"));
    add(new Guest(101, "pve1", "qemu", "db1", "stopped", "prod;db"));
    add(new Guest(102, "pve2", "qemu", "test1", "stopped", ""));
    add(new Guest(200, "pve1", "lxc", "dns", "running", "infra"));
    snaps.put(100L, new CopyOnWriteArrayList<>(List.of(new Snap("before-upgrade", "first", 1_765_000_000L, false))));
  }

  private void listen(int port) throws IOException {
    server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(cert.context));
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", this::handle);
    server.start();
  }

  static FakePve start() throws Exception {
    return new FakePve(TestCert.make("pve1.test"));
  }

  FakePve add(Guest g) {
    guests.put(g.vmid, g);
    return this;
  }

  /** The server's address, such as {@code https://127.0.0.1:34567}. */
  String address() {
    return "https://127.0.0.1:" + server.getAddress().getPort();
  }

  String fingerprint() {
    return cert.fingerprint();
  }

  /** The fingerprint in the other forms people paste it in. */
  String fingerprintPlain() {
    return fingerprint().replace(":", "").toLowerCase();
  }

  /** Presents another certificate from now on, as a server does when its certificate is renewed. */
  void renewCertificate() throws Exception {
    cert = TestCert.make("pve1.renewed.test");
    int port = server.getAddress().getPort();
    server.stop(0);
    listen(port);
  }

  FakePve deny(String privilege) {
    denied.add(privilege);
    return this;
  }

  /** The next request whose "METHOD path" matches this regex gets the fault. */
  FakePve onNext(String methodAndPathRegex, Fault fault) {
    synchronized (faults) {
      faults.add(new Object[] {methodAndPathRegex, fault});
    }
    return this;
  }

  /** Tasks stay running for this many looks. */
  FakePve taskLooks(int looks) {
    taskLooks = looks;
    return this;
  }

  /** Runs once a command has started its task, before Proxmox answers it. */
  volatile Runnable afterCommand = () -> {};

  /** Every task started so far has ended. */
  FakePve endTasks() {
    tasks.values().forEach(t -> t.looksLeft.set(0));
    return this;
  }

  /** The next task ends with this exit status. */
  FakePve nextTaskExit(String exit) {
    nextExit = exit;
    return this;
  }

  /** This many more guests (vmid 1000 up) in the resource list, streamed as they are asked for. */
  FakePve bulk(int count) {
    bulk = count;
    return this;
  }

  List<Seen> seen(String method, String pathRegex) {
    return seen.stream()
        .filter(s -> s.method().equals(method) && s.path().matches(pathRegex))
        .toList();
  }

  // ---------------------------------------------------------------- handling

  private void handle(HttpExchange x) throws IOException {
    requests.incrementAndGet();
    try {
      String method = x.getRequestMethod();
      String raw = x.getRequestURI().getRawPath();
      String path = raw.startsWith("/api2/json") ? raw.substring("/api2/json".length()) : null;
      Map<String, String> query = parse(x.getRequestURI().getRawQuery());
      Map<String, String> form =
          parse(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      String auth = x.getRequestHeaders().getFirst("Authorization");
      if (path == null) {
        send(x, 404, "{\"data\":null}");
        return;
      }
      Seen s = new Seen(method, path, query, form, auth);
      seen.add(s);
      if (!("PVEAPIToken=" + TOKEN_ID + "=" + SECRET).equals(auth)) {
        send(x, 401, "{\"data\":null,\"message\":\"invalid token\"}");
        return;
      }
      Fault fault = takeFault(method + " " + path);
      if (fault != null && !fault.afterDoing) {
        if (fault.drop) {
          x.close();
          return;
        }
        if (fault.silent) {
          try {
            release.await();
          } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
          }
          x.close();
          return;
        }
        send(x, fault.status, fault.body);
        return;
      }
      Answer a = route(s);
      if (fault != null) { // afterDoing: it happened, the answer never arrives
        x.close();
        return;
      }
      if (a.stream != null) {
        x.getResponseHeaders().add("Content-Type", "application/json");
        x.sendResponseHeaders(200, 0);
        try (OutputStream out = x.getResponseBody()) {
          a.stream.write(out);
        }
        return;
      }
      send(x, a.status, a.body);
    } catch (IOException | RuntimeException e) {
      try {
        x.close();
      } catch (RuntimeException ignored) {
        // already closed
      }
    }
  }

  private Fault takeFault(String methodAndPath) {
    synchronized (faults) {
      for (var it = faults.iterator(); it.hasNext(); ) {
        Object[] f = it.next();
        if (methodAndPath.matches((String) f[0])) {
          it.remove();
          return (Fault) f[1];
        }
      }
    }
    return null;
  }

  private static void send(HttpExchange x, int status, String body) throws IOException {
    byte[] b = body.getBytes(StandardCharsets.UTF_8);
    x.getResponseHeaders().add("Content-Type", "application/json");
    x.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
    if (b.length > 0) {
      try (OutputStream out = x.getResponseBody()) {
        out.write(b);
      }
    } else {
      x.close();
    }
  }

  private static Map<String, String> parse(String q) {
    Map<String, String> m = new LinkedHashMap<>();
    if (q == null || q.isEmpty()) {
      return m;
    }
    for (String pair : q.split("&")) {
      int eq = pair.indexOf('=');
      String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
      String v = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
      m.put(k, v);
    }
    return m;
  }

  // ---------------------------------------------------------------- the API

  interface Streamed {
    void write(OutputStream out) throws IOException;
  }

  private record Answer(int status, String body, Streamed stream) {
    Answer(int status, String body) {
      this(status, body, null);
    }
  }

  private static Answer data(Object o) {
    ObjectNode n = F.objectNode();
    n.set("data", JSON.valueToTree(o));
    return new Answer(200, n.toString());
  }

  /** Proxmox's error answer: its message (the reason it also puts in the status line). */
  static Answer error(int status, String message) {
    ObjectNode n = F.objectNode();
    n.putNull("data");
    n.put("message", message + "\n");
    return new Answer(status, n.toString());
  }

  private Answer route(Seen s) {
    PveSpec.Route route = null;
    Matcher m = null;
    boolean pathKnown = false;
    for (PveSpec.Route r : PveSpec.ROUTES) {
      Matcher mm = r.match(s.path());
      if (mm.matches()) {
        pathKnown = true;
        if (r.method().equals(s.method())) {
          route = r;
          m = mm;
          break;
        }
      }
    }
    if (route == null) {
      return error(
          501,
          pathKnown
              ? "Method '" + s.method() + " " + s.path() + "' not implemented"
              : "Path '" + s.path() + "' not found");
    }
    Map<String, String> given = new LinkedHashMap<>(s.query());
    given.putAll(s.form());
    ObjectNode errors = F.objectNode();
    for (var e : given.entrySet()) {
      String type = route.params().get(e.getKey());
      if (type == null) {
        type = route.params().get("!" + e.getKey());
      }
      if (type == null) {
        errors.put(e.getKey(), "property is not defined in schema and the schema does not allow additional properties");
      } else {
        String bad = PveSpec.check(type, e.getValue());
        if (bad != null) {
          errors.put(e.getKey(), bad);
        }
      }
    }
    for (String p : route.params().keySet()) {
      if (p.startsWith("!") && !given.containsKey(p.substring(1))) {
        errors.put(p.substring(1), "property is missing and it is not optional");
      }
    }
    if (!errors.isEmpty()) {
      ObjectNode n = F.objectNode();
      n.putNull("data");
      n.set("errors", errors);
      n.put("message", "Parameter verification failed.\n");
      return new Answer(400, n.toString());
    }
    String node = group(m, "node");
    String vmidText = group(m, "vmid");
    long vmid = vmidText == null ? -1 : Long.parseLong(vmidText);
    if (route.privilege() != null && denied.contains(route.privilege())) {
      String where = vmidText != null ? "/vms/" + vmid : node != null ? "/nodes/" + node : "/";
      return error(403, "Permission check failed (" + where + ", " + route.privilege() + ")");
    }
    String id = route.id();
    switch (id) {
      case "version":
        return data(Map.of("version", "8.3.2", "release", "8.3", "repoid", "abcdef123"));
      case "nodes":
        return data(List.of(Map.of("node", "pve1", "status", "online"), Map.of("node", "pve2", "status", "online")));
      case "resources":
        return resources(given.get("type"));
      case "node-status":
        if (!node.equals("pve1") && !node.equals("pve2")) {
          return error(500, "hostname lookup '" + node + "' failed - failed to get address info for: " + node + ": Name or service not known");
        }
        return data(
            Map.of(
                "uptime", 12345,
                "cpu", 0.02,
                "memory", Map.of("total", 17179869184L, "used", 4294967296L, "free", 12884901888L),
                "loadavg", List.of("0.10", "0.20", "0.30"),
                "pveversion", "pve-manager/8.3.2/abcdef"));
      case "task-status":
        return taskStatus(node, group(m, "upid"));
      case "task-log":
        return data(List.of(Map.of("n", 1, "t", "starting task")));
      default:
        break;
    }
    // the guest paths: qemu-… or lxc-…
    String type = id.startsWith("qemu-") ? "qemu" : "lxc";
    String action = id.substring(type.length() + 1);
    Guest g = guests.get(vmid);
    if (g == null || !g.node.equals(node) || !g.type.equals(type)) {
      return error(
          500,
          "Configuration file 'nodes/" + node + "/" + (type.equals("qemu") ? "qemu-server" : "lxc") + "/" + vmid + ".conf' does not exist");
    }
    switch (action) {
      case "current":
        return data(
            Map.of(
                "vmid", vmid,
                "name", g.name,
                "status", g.status,
                "cpu", g.status.equals("running") ? 0.05 : 0,
                "mem", g.status.equals("running") ? 1073741824L : 0,
                "maxmem", 2147483648L,
                "uptime", g.status.equals("running") ? 3600 : 0));
      case "config":
        return data(Map.of("name", g.name, "memory", 2048, "cores", 2));
      case "config-put":
        return data(null);
      case "snapshots":
        {
          ArrayNode list = F.arrayNode();
          list.addObject().put("name", "current").put("description", "You are here!");
          for (Snap sn : snaps.computeIfAbsent(vmid, k -> new CopyOnWriteArrayList<>())) {
            list.addObject()
                .put("name", sn.name())
                .put("description", sn.description())
                .put("snaptime", sn.time())
                .put("vmstate", sn.vmstate() ? 1 : 0)
                .put("parent", "");
          }
          ObjectNode n = F.objectNode();
          n.set("data", list);
          return new Answer(200, n.toString());
        }
      case "snapshot":
        {
          String name = given.get("snapname");
          List<Snap> l = snaps.computeIfAbsent(vmid, k -> new CopyOnWriteArrayList<>());
          if (l.stream().anyMatch(sn -> sn.name().equals(name))) {
            return error(500, "snapshot name '" + name + "' already exists");
          }
          l.add(new Snap(name, given.getOrDefault("description", ""), 1_766_000_000L, "1".equals(given.get("vmstate"))));
          return task(node, (type.equals("qemu") ? "qmsnapshot" : "vzsnapshot"), vmid);
        }
      case "rollback":
        {
          String name = group(m, "snap");
          if (snaps.getOrDefault(vmid, List.of()).stream().noneMatch(sn -> sn.name().equals(name))) {
            return error(500, "snapshot '" + name + "' does not exist");
          }
          if ("1".equals(given.get("start"))) {
            g.status = "running";
          } else {
            g.status = "stopped";
          }
          return task(node, (type.equals("qemu") ? "qmrollback" : "vzrollback"), vmid);
        }
      case "snapshot-delete":
        {
          String name = group(m, "snap");
          List<Snap> l = snaps.getOrDefault(vmid, new ArrayList<>());
          if (l.stream().noneMatch(sn -> sn.name().equals(name))) {
            return error(500, "snapshot '" + name + "' does not exist");
          }
          l.removeIf(sn -> sn.name().equals(name));
          return task(node, (type.equals("qemu") ? "qmdelsnapshot" : "vzdelsnapshot"), vmid);
        }
      case "start":
        g.status = "running";
        return task(node, type.equals("qemu") ? "qmstart" : "vzstart", vmid);
      case "shutdown":
      case "stop":
        g.status = "stopped";
        return task(node, type.equals("qemu") ? "qm" + action : "vz" + action, vmid);
      case "reboot":
        return task(node, type.equals("qemu") ? "qmreboot" : "vzreboot", vmid);
      case "suspend":
      case "resume":
        return task(node, type.equals("qemu") ? "qm" + action : "vz" + action, vmid);
      default:
        return error(501, "Method '" + s.method() + " " + s.path() + "' not implemented");
    }
  }

  private static String group(Matcher m, String name) {
    try {
      return m.group(name);
    } catch (IllegalArgumentException none) {
      return null;
    }
  }

  private Answer resources(String type) {
    List<Object> out = new ArrayList<>();
    if (type == null || type.equals("node")) {
      out.add(new TreeMap<>(Map.of("id", "node/pve1", "type", "node", "node", "pve1", "status", "online", "cpu", 0.02, "maxcpu", 8, "mem", 4294967296L, "maxmem", 17179869184L, "uptime", 12345)));
      out.add(new TreeMap<>(Map.of("id", "node/pve2", "type", "node", "node", "pve2", "status", "online", "cpu", 0.01, "maxcpu", 4, "mem", 1073741824L, "maxmem", 8589934592L, "uptime", 999)));
    }
    if (type == null || type.equals("storage")) {
      out.add(new TreeMap<>(Map.of("id", "storage/pve1/local", "type", "storage", "storage", "local", "node", "pve1", "status", "available", "disk", 1000L, "maxdisk", 100000L, "content", "iso,vztmpl")));
      out.add(new TreeMap<>(Map.of("id", "storage/pve2/local", "type", "storage", "storage", "local", "node", "pve2", "status", "available", "disk", 500L, "maxdisk", 50000L, "content", "iso,vztmpl")));
    }
    if (type == null || type.equals("vm")) {
      for (Guest g : guests.values()) {
        TreeMap<String, Object> e = new TreeMap<>();
        e.put("id", g.type + "/" + g.vmid);
        e.put("type", g.type);
        e.put("vmid", g.vmid);
        e.put("node", g.node);
        e.put("name", g.name);
        e.put("status", g.status);
        e.put("maxmem", 2147483648L);
        e.put("mem", g.status.equals("running") ? 1073741824L : 0L);
        e.put("cpu", g.status.equals("running") ? 0.05 : 0.0);
        e.put("maxcpu", 2);
        e.put("uptime", g.status.equals("running") ? 3600 : 0);
        if (!g.tags.isEmpty()) {
          e.put("tags", g.tags);
        }
        out.add(e);
      }
      int n = bulk;
      if (n > 0) {
        List<Object> head = out;
        return new Answer(
            200,
            null,
            body -> {
              body.write("{\"data\":[".getBytes(StandardCharsets.UTF_8));
              boolean first = true;
              for (Object o : head) {
                body.write(((first ? "" : ",") + JSON.writeValueAsString(o)).getBytes(StandardCharsets.UTF_8));
                first = false;
              }
              for (int i = 0; i < n; i++) {
                long id = 1000L + i;
                String e =
                    "{\"id\":\"qemu/" + id + "\",\"type\":\"qemu\",\"vmid\":" + id
                        + ",\"node\":\"pve1\",\"name\":\"bulk-" + id
                        + "\",\"status\":\"running\",\"maxmem\":2147483648,\"mem\":1073741824,\"cpu\":0.01,"
                        + "\"maxcpu\":2,\"uptime\":3600,\"tags\":\"bulk;load\"}";
                body.write(((first ? "" : ",") + e).getBytes(StandardCharsets.UTF_8));
                first = false;
              }
              body.write("]}".getBytes(StandardCharsets.UTF_8));
            });
      }
    }
    return data(out);
  }

  private Answer task(String node, String type, long vmid) {
    String upid =
        String.format(
            "UPID:%s:%08X:%08X:%08X:%s:%d:%s:",
            node, counter.incrementAndGet(), 0x5000, 0x67A0B1C2, type, vmid, TOKEN_ID);
    tasks.put(upid, new Task(node, nextExit, taskLooks));
    nextExit = "OK";
    afterCommand.run();
    ObjectNode n = F.objectNode();
    n.put("data", upid);
    return new Answer(200, n.toString());
  }

  private Answer taskStatus(String node, String upid) {
    Task t = tasks.get(upid);
    if (t == null || !t.node.equals(node)) {
      return error(500, "no such task");
    }
    boolean running = t.looksLeft.getAndDecrement() > 0;
    Map<String, Object> st = new LinkedHashMap<>();
    st.put("upid", upid);
    st.put("node", t.node);
    st.put("pid", 4096);
    st.put("pstart", 20480);
    st.put("starttime", 1_767_000_000L);
    st.put("type", "qmshutdown");
    st.put("id", "100");
    st.put("user", TOKEN_ID);
    st.put("status", running ? "running" : "stopped");
    if (!running) {
      st.put("exitstatus", t.exit);
    }
    return data(st);
  }

  @Override
  public void close() {
    release.countDown();
    server.stop(0);
    ((java.util.concurrent.ExecutorService) server.getExecutor()).shutdownNow();
  }
}
