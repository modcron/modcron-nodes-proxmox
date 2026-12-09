// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The part of Proxmox VE's API the stand-in knows, written from Proxmox's API documentation
 * (pve.proxmox.com/pve-docs/api-viewer): each path with its method, and the parameters it takes
 * with their types, which of them are required, and the privilege the call needs. The stand-in
 * refuses what Proxmox's own schema would: a parameter the path does not have, a missing required
 * one, a wrong type. {@code ApiDocCheck} compares this table with the real documentation when a copy
 * of it is given.
 */
final class PveSpec {
  private PveSpec() {}

  /** One path and method. {@code params} maps a name to its type; a leading '!' marks required. */
  record Route(
      String id,
      String method,
      Pattern path,
      Map<String, String> params,
      String privilege,
      String docPath) {

    Matcher match(String p) {
      return path.matcher(p);
    }
  }

  static final String NODE = "(?<node>[A-Za-z0-9.-]+)";
  static final String VMID = "(?<vmid>[0-9]+)";

  static final List<Route> ROUTES = new ArrayList<>();

  private static void add(
      String id, String method, String regex, String doc, String privilege, String... params) {
    Map<String, String> m = new LinkedHashMap<>();
    for (int i = 0; i < params.length; i += 2) {
      m.put(params[i], params[i + 1]);
    }
    ROUTES.add(new Route(id, method, Pattern.compile(regex), m, privilege, doc));
  }

  static {
    add("version", "GET", "/version", "/version", null);
    add(
        "resources",
        "GET",
        "/cluster/resources",
        "/cluster/resources",
        null,
        "type",
        "enum:vm|storage|node|sdn");
    add("nodes", "GET", "/nodes", "/nodes", null);
    add(
        "node-status",
        "GET",
        "/nodes/" + NODE + "/status",
        "/nodes/{node}/status",
        "Sys.Audit");
    add(
        "task-status",
        "GET",
        "/nodes/" + NODE + "/tasks/(?<upid>UPID:[^/]+)/status",
        "/nodes/{node}/tasks/{upid}/status",
        null);
    add(
        "task-log",
        "GET",
        "/nodes/" + NODE + "/tasks/(?<upid>UPID:[^/]+)/log",
        "/nodes/{node}/tasks/{upid}/log",
        null,
        "limit",
        "int",
        "start",
        "int");
    for (String t : new String[] {"qemu", "lxc"}) {
      boolean vm = t.equals("qemu");
      String g = "/nodes/" + NODE + "/" + t + "/" + VMID;
      String d = "/nodes/{node}/" + t + "/{vmid}";
      add(t + "-current", "GET", g + "/status/current", d + "/status/current", "VM.Audit");
      add(t + "-config", "GET", g + "/config", d + "/config", "VM.Audit");
      add(
          t + "-config-put",
          "PUT",
          g + "/config",
          d + "/config",
          "VM.Config.Options",
          "description",
          "string",
          "cores",
          "int",
          "memory",
          "string");
      add(
          t + "-start",
          "POST",
          g + "/status/start",
          d + "/status/start",
          "VM.PowerMgmt",
          vm ? new String[] {"skiplock", "bool", "timeout", "int"} : new String[] {"skiplock", "bool", "debug", "bool"});
      add(
          t + "-shutdown",
          "POST",
          g + "/status/shutdown",
          d + "/status/shutdown",
          "VM.PowerMgmt",
          vm
              ? new String[] {"forceStop", "bool", "keepActive", "bool", "skiplock", "bool", "timeout", "int"}
              : new String[] {"forceStop", "bool", "timeout", "int"});
      add(
          t + "-stop",
          "POST",
          g + "/status/stop",
          d + "/status/stop",
          "VM.PowerMgmt",
          vm
              ? new String[] {"keepActive", "bool", "overrule-shutdown", "bool", "skiplock", "bool", "timeout", "int"}
              : new String[] {"overrule-shutdown", "bool", "skiplock", "bool"});
      add(t + "-reboot", "POST", g + "/status/reboot", d + "/status/reboot", "VM.PowerMgmt", "timeout", "int");
      add(
          t + "-suspend",
          "POST",
          g + "/status/suspend",
          d + "/status/suspend",
          "VM.PowerMgmt",
          vm ? new String[] {"skiplock", "bool", "todisk", "bool", "statestorage", "string"} : new String[] {});
      add(
          t + "-resume",
          "POST",
          g + "/status/resume",
          d + "/status/resume",
          "VM.PowerMgmt",
          vm ? new String[] {"skiplock", "bool", "nocheck", "bool"} : new String[] {});
      add(t + "-snapshots", "GET", g + "/snapshot", d + "/snapshot", "VM.Audit");
      add(
          t + "-snapshot",
          "POST",
          g + "/snapshot",
          d + "/snapshot",
          "VM.Snapshot",
          vm
              ? new String[] {"!snapname", "snapname", "description", "string", "vmstate", "bool"}
              : new String[] {"!snapname", "snapname", "description", "string"});
      add(
          t + "-rollback",
          "POST",
          g + "/snapshot/(?<snap>[^/]+)/rollback",
          d + "/snapshot/{snapname}/rollback",
          "VM.Snapshot.Rollback",
          "start",
          "bool");
      add(
          t + "-snapshot-delete",
          "DELETE",
          g + "/snapshot/(?<snap>[^/]+)",
          d + "/snapshot/{snapname}",
          "VM.Snapshot",
          "force",
          "bool");
    }
  }

  /** The words Proxmox uses for a parameter that is wrong, or null when it is fine. */
  static String check(String type, String value) {
    switch (type) {
      case "int":
        try {
          if (Long.parseLong(value) < 0) {
            return "value must have a minimum value of 0";
          }
        } catch (NumberFormatException e) {
          return "value '" + value + "' is not a valid integer";
        }
        return null;
      case "bool":
        return List.of("0", "1", "yes", "no", "true", "false", "on", "off").contains(value.toLowerCase())
            ? null
            : "type check ('boolean') failed - got '" + value + "'";
      case "snapname":
        return value.matches("[A-Za-z][A-Za-z0-9_-]+") && value.length() <= 40
            ? null
            : "value does not look like a valid config ID";
      default:
        if (type.startsWith("enum:")) {
          return List.of(type.substring(5).split("\\|")).contains(value)
              ? null
              : "value '" + value + "' does not have a value in the enumeration '" + type.substring(5).replace('|', ',') + "'";
        }
        return null;
    }
  }
}
