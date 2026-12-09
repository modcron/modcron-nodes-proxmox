// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Compares the stand-in's table of Proxmox's API ({@link PveSpec}) with Proxmox's own
 * documentation, when a copy of it is given: set {@code PVE_APIDOC} to the path of {@code apidoc.js},
 * which pve.proxmox.com/pve-docs/api-viewer/apidoc.js serves. It is never fetched by the build or
 * the tests; without it this test is skipped and says so.
 */
class ApiDocCheck {

  @Test
  void theStandInsTableAgreesWithProxmoxsDocumentation() throws Exception {
    String file = System.getenv("PVE_APIDOC");
    assumeTrue(file != null && !file.isBlank(), "PVE_APIDOC (a copy of Proxmox's apidoc.js) is not set");
    String js = Files.readString(Path.of(file));
    JsonMapper mapper = JsonMapper.builder().build();
    // the schema is the first array; the file goes on with other code
    JsonNode tree = mapper.readTree(js.substring(js.indexOf('['), js.indexOf("\n]\n;") + 2));
    Map<String, JsonNode> byPath = new HashMap<>();
    walk(tree, byPath);
    List<String> wrong = new ArrayList<>();
    for (PveSpec.Route r : PveSpec.ROUTES) {
      JsonNode info = byPath.get(r.docPath());
      JsonNode m = info == null ? null : info.path("info").path(r.method());
      if (m == null || m.isMissingNode()) {
        wrong.add(r.method() + " " + r.docPath() + " is not in the documentation");
        continue;
      }
      JsonNode docParams = m.path("parameters").path("properties");
      for (var p : r.params().entrySet()) {
        boolean required = p.getKey().startsWith("!");
        String name = required ? p.getKey().substring(1) : p.getKey();
        JsonNode d = docParams.path(name);
        if (d.isMissingNode()) {
          wrong.add(r.method() + " " + r.docPath() + ": no parameter " + name);
          continue;
        }
        if (required == (d.path("optional").asInt(0) == 1)) {
          wrong.add(r.method() + " " + r.docPath() + ": " + name + " required-ness differs");
        }
        String type = p.getValue();
        String docType = d.path("type").asString("");
        if ((type.equals("int") && !docType.equals("integer"))
            || (type.equals("bool") && !docType.equals("boolean"))) {
          wrong.add(r.method() + " " + r.docPath() + ": " + name + " is " + docType + ", not " + type);
        }
      }
      // the stand-in takes every parameter the documentation lists for what the nodes send
      for (String sent : List.of("timeout", "forceStop", "snapname", "description", "vmstate", "start", "force", "type")) {
        if (!docParams.path(sent).isMissingNode()
            && !r.docPath().contains("{" + sent + "}") // in the path, not a parameter
            && !r.params().containsKey(sent)
            && !r.params().containsKey("!" + sent)
            && List.of("shutdown", "reboot", "snapshot", "rollback", "snapshot-delete", "resources")
                .stream()
                .anyMatch(r.id()::endsWith)) {
          wrong.add(r.method() + " " + r.docPath() + ": the stand-in lacks the parameter " + sent);
        }
      }
    }
    assertThat(wrong).isEmpty();
  }

  private static void walk(JsonNode nodes, Map<String, JsonNode> out) {
    for (JsonNode n : nodes) {
      out.put(n.path("path").asString(""), n);
      walk(n.path("children"), out);
    }
  }
}
