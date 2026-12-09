// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** The stand-in Proxmox server with a service for it, and harnesses for each node type. */
final class Pve implements AutoCloseable {
  final FakePve fake;

  private Pve(FakePve fake) {
    this.fake = fake;
  }

  static Pve start() throws Exception {
    return new Pve(FakePve.start());
  }

  /** The service "pve": the stand-in, trusted by its fingerprint. */
  ProxmoxServer server() {
    return new ProxmoxServer(fake.address(), FakePve.TOKEN_ID, FakePve.SECRET, fake.fingerprint());
  }

  /** The same service with other trust (or none: null). */
  ProxmoxServer server(String fingerprint) {
    return new ProxmoxServer(fake.address(), FakePve.TOKEN_ID, FakePve.SECRET, fingerprint);
  }

  /** Power for tests: the waits between looks at a task take no time. */
  @NodeType(id = "proxmox-power-quick", name = "Proxmox Power", category = "proxmox")
  public static class QuickPower extends ProxmoxPower {
    @Override
    protected void pause(NodeHost<Config> host, Duration time) {}
  }

  @NodeType(id = "proxmox-snapshot-quick", name = "Proxmox Snapshot", category = "proxmox")
  public static class QuickSnapshot extends ProxmoxSnapshot {
    @Override
    protected void pause(NodeHost<Config> host, Duration time) {}
  }

  @NodeType(id = "proxmox-call-quick", name = "Proxmox Call", category = "proxmox")
  public static class QuickCall extends ProxmoxCall {
    @Override
    protected void pause(NodeHost<Config> host, Duration time) {}
  }

  private NodeHarness.Builder harness(Class<?> type, Map<String, ?> config, ProxmoxServer server) {
    Map<String, Object> c = new HashMap<>(config);
    c.putIfAbsent("server", "pve");
    return NodeHarness.of(type).config(c).service("pve", server);
  }

  NodeHarness.Builder status(Map<String, ?> config) {
    return harness(ProxmoxStatus.class, config, server());
  }

  NodeHarness.Builder list(Map<String, ?> config) {
    return harness(ProxmoxList.class, config, server());
  }

  NodeHarness.Builder power(Map<String, ?> config) {
    return harness(QuickPower.class, config, server());
  }

  NodeHarness.Builder snapshot(Map<String, ?> config) {
    return harness(QuickSnapshot.class, config, server());
  }

  NodeHarness.Builder call(Map<String, ?> config) {
    return harness(QuickCall.class, config, server());
  }

  /** A harness for any of them with other service settings. */
  NodeHarness.Builder with(Class<?> type, Map<String, ?> config, ProxmoxServer server) {
    return harness(type, config, server);
  }

  @Override
  public void close() {
    fake.close();
  }
}
