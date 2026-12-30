// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.ShutdownMode;
import com.modcron.engine.configuration.Connection;
import com.modcron.engine.configuration.EngineSettings;
import com.modcron.engine.configuration.Flow;
import com.modcron.engine.configuration.Node;
import com.modcron.engine.spi.InMemoryConfigurationRepository;
import com.modcron.engine.spi.InMemoryContextRepository;
import com.modcron.engine.spi.InMemoryInboxRepository;
import com.modcron.node.Context;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.node.Triggerable;
import com.modcron.testing.NodeHarness;
import com.modcron.testing.TestServices;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/**
 * Guards against a change sent to Proxmox twice: a stop or a deploy that falls in the wait for a
 * task puts the message back into the inbox, and the node, handling it again from the start, once
 * sent the command a second time (a guest rebooted twice).
 */
class WaitCutTest {
  private static final Map<String, BlockingQueue<Message>> SEEN = new ConcurrentHashMap<>();

  /** The threads of the handlers that are about to wait; their next park is the engine's wait. */
  private static final Set<Thread> WAITING = ConcurrentHashMap.newKeySet();

  /** How many of the next waits end in a crash of the node. */
  private static final AtomicInteger CRASHES = new AtomicInteger();

  private static BlockingQueue<Message> seen(String node) {
    return SEEN.computeIfAbsent(node, k -> new LinkedBlockingQueue<>());
  }

  /** Waits in the engine's wait until it is cut, however long a look's pause would be. */
  private static void untilCut(NodeHost<?> host) {
    if (CRASHES.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
      throw new IllegalStateException("a crash during the wait");
    }
    WAITING.add(Thread.currentThread());
    host.sleep(Duration.ofHours(1));
  }

  @NodeType(id = "power-cut", name = "Proxmox Power", category = "proxmox")
  public static class Power extends ProxmoxPower {
    @Override
    protected void pause(NodeHost<Config> host, Duration time) {
      untilCut(host);
    }
  }

  @NodeType(id = "snapshot-cut", name = "Proxmox Snapshot", category = "proxmox")
  public static class Snapshot extends ProxmoxSnapshot {
    @Override
    protected void pause(NodeHost<Config> host, Duration time) {
      untilCut(host);
    }
  }

  @NodeType(id = "call-cut", name = "Proxmox Call", category = "proxmox")
  public static class Call extends ProxmoxCall {
    @Override
    protected void pause(NodeHost<Config> host, Duration time) {
      untilCut(host);
    }
  }

  @NodeType(id = "t-manual", name = "Manual")
  public static class Manual implements TriggerNode<Manual.Config>, Triggerable<Manual.Config> {
    public record Config(String note) {}

    @Override
    public void start(TriggerHost<Config> host) {}

    @Override
    public void trigger(TriggerHost<Config> host, JsonNode payload) {
      host.emit("out", host.newMessage(payload));
    }
  }

  @NodeType(id = "t-collect", name = "Collect", outputs = {})
  public static class Collect implements ProcessNode<Collect.Config> {
    public record Config(String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      seen(host.node().id()).add(in);
      return Outputs.none();
    }
  }

  /** A clock a test moves by hand. */
  private static final class HandClock extends Clock {
    private volatile Instant now = Instant.parse("2026-01-05T10:00:00Z");

    void pass(Duration d) {
      now = now.plus(d);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }

  private final InMemoryConfigurationRepository configurations = new InMemoryConfigurationRepository();
  private final InMemoryInboxRepository inboxes = new InMemoryInboxRepository();
  private final InMemoryContextRepository contexts = new InMemoryContextRepository();
  private final HandClock clock = new HandClock();
  private Pve pve;
  private TestServices services;
  private Engine engine;

  @BeforeEach
  void up() throws Exception {
    SEEN.clear();
    WAITING.clear();
    CRASHES.set(0);
    pve = Pve.start();
    pve.fake.taskLooks(1000);
    services = new TestServices().service("pve", pve.server());
    engine = server();
    services.putInto(engine);
  }

  @AfterEach
  void down() {
    // not close(): it would drain, and a message a test leaves waiting holds that up for a minute
    engine.shutdown(ShutdownMode.SOFT, Duration.ZERO);
    pve.close();
  }

  private Engine server() {
    Engine e =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(
                Power.class, Snapshot.class, Call.class, Manual.class, Collect.class, ProxmoxServer.class)
            .configurationRepository(configurations)
            .inboxRepository(inboxes)
            .contextRepository(contexts)
            .serviceCredentials(services.credentials())
            .clock(clock)
            .build();
    e.start();
    return e;
  }

  private static Node node(String id, String type, String config) {
    return new Node(id, null, id, type, FakePve.JSON.readTree(config.replace('\'', '"')), null, null);
  }

  private static Connection wire(String from, String output, String to) {
    return new Connection(from + "-" + output, new Connection.From(from, output), new Connection.To(to));
  }

  private void deploy(String type, String config) {
    deploy(type, config, 1, "err");
  }

  /** @param errorsTo the node the error output goes to: "err", or "p" for a loop that tries again */
  private void deploy(String type, String config, int workers, String errorsTo) {
    EngineSettings settings =
        new EngineSettings(null, 1, null, null, null, workers, null, null, null, null);
    String namespace = engine.configure().draft().configuration().namespaces().getFirst().id();
    engine
        .configure()
        .putFlow(
            new Flow(
                "f", namespace, "f", "",
                List.of(
                    node("m", "t-manual", "{}"),
                    new Node("p", null, "p", type, node("p", type, config).config(), settings, null),
                    node("got", "t-collect", "{}"),
                    node("err", "t-collect", "{}")),
                List.of(wire("m", "out", "p"), wire("p", "out", "got"), wire("p", "error", errorsTo)),
                List.of()));
    engine.configure().deploy("test");
  }

  private void send() {
    String namespace = engine.configure().draft().configuration().namespaces().getFirst().id();
    engine.operate().trigger(namespace, "m", FakePve.JSON.readTree("{\"keep\":1}"), null, null);
  }

  /** Until the handler is in the engine's wait: a cut before it is another case. */
  private void awaitTheWait() throws InterruptedException {
    awaitTheWait(1);
  }

  private void awaitTheWait(int handlers) throws InterruptedException {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < end) {
      long parked =
          WAITING.stream()
              .map(Thread::getState)
              .filter(t -> t == Thread.State.WAITING || t == Thread.State.TIMED_WAITING)
              .count();
      if (parked == handlers) {
        return;
      }
      Thread.sleep(5);
    }
    throw new AssertionError("The node never waited for the task; error output: " + seen("err"));
  }

  private void stopAndStart() {
    engine.shutdown(ShutdownMode.SOFT, Duration.ZERO);
    engine = server();
  }

  private Map<String, JsonNode> kept() {
    return engine.operate().context(Context.Level.NODE, "p");
  }

  private static String config(String type, String resultPath) {
    String rest =
        switch (type) {
          case "power-cut" -> "'vmid':'100','action':'reboot'";
          case "snapshot-cut" -> "'vmid':'100','operation':'create','snapshot':'nightly'";
          default -> "'method':'POST','path':'/nodes/pve1/qemu/100/status/reboot'";
        };
    return "{'server':'pve','waitForTask':true,'waitSeconds':120,'resultPath':'" + resultPath + "'," + rest + "}";
  }

  @ParameterizedTest(name = "{0}, cut by a {1}")
  @CsvSource({
    "power-cut,deploy", "power-cut,stop",
    "snapshot-cut,deploy", "snapshot-cut,stop",
    "call-cut,deploy", "call-cut,stop"
  })
  void aWaitThatWasCutGoesOnWithTheSameTaskAndSendsNothingAgain(String type, String cut)
      throws Exception {
    deploy(type, config(type, "payload.first"));
    send();
    awaitTheWait();
    assertThat(pve.fake.seen("POST", ".*")).hasSize(1);
    String upid = kept().values().iterator().next().path("upid").asString();
    assertThat(upid).startsWith("UPID:pve1:");

    pve.fake.endTasks();
    if (cut.equals("deploy")) {
      deploy(type, config(type, "payload.second"));
    } else {
      stopAndStart();
    }

    Message out = seen("got").poll(30, TimeUnit.SECONDS);
    assertThat(out).as("the result; error output: " + seen("err")).isNotNull();
    JsonNode r = out.payload().path(cut.equals("deploy") ? "second" : "first");
    assertThat(r.path("upid").asString()).isEqualTo(upid);
    assertThat(r.path("finished").asBoolean()).isTrue();
    assertThat(r.path("ok").asBoolean()).isTrue();
    assertThat(pve.fake.seen("POST", ".*")).as("the command was sent once").hasSize(1);
    assertThat(seen("err")).isEmpty();
    assertThat(kept()).as("nothing is kept once the task has ended").isEmpty();
  }

  @Test
  void aDeployThatChangesTheActionDoesNotCarryOutASecondOneForTheSameMessage() throws Exception {
    deploy("power-cut", config("power-cut", "payload.r"));
    send();
    awaitTheWait();
    pve.fake.endTasks();
    deploy("power-cut", config("power-cut", "payload.r").replace("reboot", "stop"));
    JsonNode r = seen("got").poll(30, TimeUnit.SECONDS).payload().path("r");
    assertThat(r.path("action").asString()).as("what was done, not what is set now").isEqualTo("reboot");
    assertThat(pve.fake.seen("POST", ".*")).hasSize(1);

    pve.fake.taskLooks(0);
    send();
    r = seen("got").poll(30, TimeUnit.SECONDS).payload().path("r");
    assertThat(r.path("action").asString()).as("the next message").isEqualTo("stop");
    assertThat(pve.fake.seen("POST", ".*")).hasSize(2);
  }

  @Test
  void theTimeLimitCountsFromTheStartOfTheTaskAcrossAStop() throws Exception {
    deploy("power-cut", config("power-cut", "payload.r"));
    send();
    awaitTheWait();
    clock.pass(Duration.ofSeconds(200)); // more than the 120 s it waits
    stopAndStart();
    Message err = seen("err").poll(30, TimeUnit.SECONDS);
    assertThat(err).isNotNull();
    assertThat(err.error().what()).contains("did not end within the 120 s").contains("UPID:pve1:");
    assertThat(pve.fake.seen("POST", ".*")).hasSize(1);
    assertThat(kept()).isEmpty();
  }

  @Test
  void aTaskIsStillKnownAfterAStopOfMoreThanTheTimeItIsKept() throws Exception {
    deploy("power-cut", config("power-cut", "payload.r"));
    send();
    awaitTheWait();
    pve.fake.endTasks();
    clock.pass(StartedTask.KEPT.plusDays(1));
    stopAndStart();
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(pve.fake.seen("POST", ".*")).hasSize(1);
  }

  @Test
  void aTaskWhoseMessageNeverCameBackIsLetGoAfterTheTimeItIsKept() throws Exception {
    deploy("power-cut", config("power-cut", "payload.r"));
    send();
    awaitTheWait();
    engine.operate().perform("default", "p", "reset", null); // the message leaves by the error output
    assertThat(seen("err").poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(kept()).hasSize(1);

    clock.pass(StartedTask.KEPT.plusDays(1));
    pve.fake.taskLooks(0);
    send();
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).isNotNull();
    assertThat(kept()).isEmpty();
  }

  @Test
  void aMessageALoopSendsBackAfterAResetStartsATaskOfItsOwn() throws Exception {
    // a reset leaves the task kept; the loop's delivery has a new id, so it is not taken for the cut one
    deploy("power-cut", config("power-cut", "payload.r"), 1, "p");
    send();
    awaitTheWait();
    String first = kept().values().iterator().next().path("upid").asString();
    pve.fake.taskLooks(0);
    engine.operate().perform("test", "p", "reset", null);
    Message out = seen("got").poll(30, TimeUnit.SECONDS);
    assertThat(out).isNotNull();
    assertThat(out.payload().path("r").path("upid").asString()).isNotEqualTo(first);
    assertThat(pve.fake.seen("POST", ".*")).as("sent again, as the loop asked").hasSize(2);
  }

  @Test
  void twoMessagesAtOnceEachGoOnWithTheirOwnTask() throws Exception {
    deploy("power-cut", config("power-cut", "payload.r"), 2, "err");
    send();
    send();
    awaitTheWait(2);
    List<String> started = kept().values().stream().map(k -> k.path("upid").asString()).toList();
    assertThat(started).hasSize(2).doesNotHaveDuplicates();
    pve.fake.endTasks();
    stopAndStart();
    List<String> ended = new ArrayList<>();
    for (int i = 0; i < 2; i++) {
      Message out = seen("got").poll(30, TimeUnit.SECONDS);
      assertThat(out).isNotNull();
      ended.add(out.payload().path("r").path("upid").asString());
    }
    assertThat(ended).containsExactlyInAnyOrderElementsOf(started);
    assertThat(pve.fake.seen("POST", ".*")).hasSize(2);
    assertThat(kept()).isEmpty();
  }

  @Test
  void theEndOfOneMessageLeavesAnothersTaskKept() throws Exception {
    deploy("power-cut", config("power-cut", "payload.r"), 2, "err");
    send();
    awaitTheWait();
    pve.fake.taskLooks(0);
    send();
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).as("the second message").isNotNull();
    assertThat(kept()).as("the first still waits").hasSize(1);
  }

  /** The service without its token secret: it can no longer be used. */
  private void loseTheTokenSecret() {
    ProxmoxServer s = pve.server();
    services.service("pve", new ProxmoxServer(s.address(), s.tokenId(), null, s.certificateFingerprint()));
  }

  @ParameterizedTest
  @ValueSource(strings = {"power-cut", "snapshot-cut", "call-cut"})
  void aServiceThatCannotBeUsedAfterAStopStillNamesTheTask(String type) throws Exception {
    deploy(type, config(type, "payload.r"));
    send();
    awaitTheWait();
    String upid = kept().values().iterator().next().path("upid").asString();
    loseTheTokenSecret();
    stopAndStart();
    Message err = seen("err").poll(30, TimeUnit.SECONDS);
    assertThat(err).as("the error; sent on: " + seen("got")).isNotNull();
    assertThat(err.error().what())
        .startsWith("Proxmox started the task " + upid + ", but asking how it went failed: ")
        .contains("GET /nodes/pve1/tasks/" + upid + "/status")
        .endsWith("before sending the command again");
    assertThat(pve.fake.seen("POST", ".*")).hasSize(1);
    assertThat(kept()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"power-cut", "snapshot-cut", "call-cut"})
  void aServiceThatChangesAsTheCommandIsSentDoesNotEndTheWait(String type) throws Exception {
    pve.fake.taskLooks(0);
    pve.fake.afterCommand = this::loseTheTokenSecret;
    deploy(type, config(type, "payload.r"));
    send();
    Message out = seen("got").poll(30, TimeUnit.SECONDS);
    assertThat(out).as("the result; error output: " + seen("err")).isNotNull();
    assertThat(out.payload().path("r").path("finished").asBoolean()).isTrue();
  }

  @Test
  void aCrashDuringTheWaitThatTheEngineRetriesGoesOnWithTheSameTask() throws Exception {
    CRASHES.set(1);
    deploy("power-cut", config("power-cut", "payload.r"));
    send();
    awaitTheWait();
    pve.fake.endTasks();
    stopAndStart();
    assertThat(seen("got").poll(30, TimeUnit.SECONDS)).as("error output: " + seen("err")).isNotNull();
    assertThat(CRASHES.get()).isZero();
    assertThat(pve.fake.seen("POST", ".*")).as("the command was sent once").hasSize(1);
  }

  @Test
  void aCallsParametersAreNotKept() throws Exception {
    deploy(
        "call-cut",
        config("call-cut", "payload.r")
            .replace("}", ",'parameters':[{'name':'timeout','value':'31'}]}"));
    send();
    awaitTheWait();
    assertThat(pve.fake.seen("POST", ".*").getFirst().form()).containsEntry("timeout", "31");
    JsonNode kept = kept().values().iterator().next();
    // the whole of what is kept: a parameter may be a password, and node context can be read
    assertThat(kept.propertyNames()).containsExactlyInAnyOrder("at", "upid", "result");
    assertThat(kept.path("result").propertyNames()).containsExactlyInAnyOrder("upid", "node", "waited");
  }

  @Test
  void aLookThatFailsEndsTheWaitAndNothingIsKept() {
    pve.fake.onNext("GET .*/tasks/.*", FakePve.Fault.reply(500, "{\"data\":null,\"message\":\"broken\"}"));
    try (NodeHarness h =
        pve.power(Map.of("vmid", "100", "action", "reboot", "waitForTask", true)).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("asking how it went failed").contains("UPID:");
      assertThat(h.context(Context.Level.NODE)).isEmpty();
      assertThat(pve.fake.seen("POST", ".*")).hasSize(1);
    }
  }

  @Test
  void eachMessageStillStartsATaskOfItsOwn() {
    pve.fake.taskLooks(2);
    try (NodeHarness h =
        pve.power(Map.of("vmid", "100", "action", "reboot", "waitForTask", true)).start()) {
      h.send("{}");
      String first = h.next("out").payload().path("proxmox").path("upid").asString();
      h.send("{}");
      String second = h.next("out").payload().path("proxmox").path("upid").asString();
      assertThat(second).isNotEqualTo(first);
      assertThat(pve.fake.seen("POST", ".*/status/reboot")).hasSize(2);
      assertThat(h.context(Context.Level.NODE)).isEmpty();
    }
  }

  @Test
  void aTaskThatEndsInAnErrorIsNotKept() {
    pve.fake.taskLooks(2).nextTaskExit("got timeout");
    try (NodeHarness h =
        pve.power(Map.of("vmid", "100", "action", "reboot", "waitForTask", true)).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("ended with an error: got timeout");
      assertThat(h.context(Context.Level.NODE)).isEmpty();
    }
  }

  @Test
  void aFullContextIsSaidAndTheNodeWaitsAllTheSame() {
    pve.fake.taskLooks(2);
    try (NodeHarness h =
        pve.power(Map.of("vmid", "100", "action", "reboot", "waitForTask", true))
            .contextBytes(1)
            .start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("proxmox").path("finished").asBoolean()).isTrue();
      assertThat(h.log()).anyMatch(l -> l.contains("could not be remembered"));
      assertThat(pve.fake.seen("POST", ".*/status/reboot")).hasSize(1);
    }
  }
}
