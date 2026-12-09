// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import java.util.List;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/** Small helpers the Proxmox nodes share. */
final class Support {
  private Support() {}

  static final JsonNodeFactory F = JsonNodeFactory.instance;

  /** A Proxmox node's name: letters, digits, dots and hyphens (never a slash). */
  static final Pattern NODE_NAME = Pattern.compile("[A-Za-z0-9]([A-Za-z0-9.-]{0,62})");

  static boolean blank(String s) {
    return s == null || s.isBlank();
  }

  /** Renders {{path}} in a field and trims it; null and blank give "". */
  static String text(String template, Message in) throws NodeError {
    if (blank(template)) {
      return "";
    }
    try {
      return Path.render(template, in).strip();
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad path in a field: " + e.getMessage(), e);
    }
  }

  /** Renders a field that must not be empty; {@code what} names it in the error. */
  static String required(String template, Message in, String what) throws NodeError {
    String t = text(template, in);
    if (t.isEmpty()) {
      throw new NodeError(
          "There is no " + what + (blank(template) ? "" : " (" + template.strip() + " is empty)"));
    }
    return t;
  }

  /** A Proxmox node's name from a field; empty gives null. */
  static String optionalNode(String template, Message in) throws NodeError {
    String n = text(template, in);
    if (n.isEmpty()) {
      return null;
    }
    return checkedNode(n);
  }

  static String checkedNode(String n) throws NodeError {
    if (!NODE_NAME.matcher(n).matches()) {
      throw new NodeError(
          "'" + cut(n, 40) + "' is not a Proxmox node name (letters, digits, dots and hyphens)");
    }
    return n;
  }

  /** A virtual machine or container ID: a whole number from 100 up. */
  static long vmid(String template, Message in) throws NodeError {
    String t = required(template, in, "ID of the virtual machine or container");
    long id;
    try {
      id = Long.parseLong(t);
    } catch (NumberFormatException e) {
      throw new NodeError(
          "The ID of a virtual machine or container is a whole number, not '" + cut(t, 40) + "'");
    }
    if (id < 100 || id > 999_999_999L) {
      throw new NodeError(
          "The ID of a virtual machine or container is a whole number from 100 to 999999999, not "
              + id);
    }
    return id;
  }

  /** Writes a result at the result path ({@code payload.proxmox} when none is set). */
  static Message write(Message in, String resultPath, JsonNode result) throws NodeError {
    try {
      return Path.parse(blank(resultPath) ? "payload.proxmox" : resultPath.strip())
          .write(in, result);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Cannot write the result: " + e.getMessage(), e);
    }
  }

  /** Checks a result path field: a valid path under payload. */
  static void checkResultPath(String resultPath, List<Problem> problems) {
    if (blank(resultPath)) {
      return;
    }
    if (!Path.isValid(resultPath.strip())) {
      problems.add(Problem.error("resultPath", "Not a valid path."));
    } else if (!Path.parse(resultPath.strip()).root().equals("payload")) {
      problems.add(Problem.error("resultPath", "The result can only be written under payload."));
    }
  }

  /** Checks the {{path}}s in a field. */
  static void checkTemplate(String field, String value, List<Problem> problems) {
    if (blank(value)) {
      return;
    }
    try {
      for (String p : Path.templatePaths(value)) {
        if (!Path.isValid(p)) {
          problems.add(Problem.error(field, "Not a valid path: {{" + p + "}}"));
        }
      }
    } catch (IllegalArgumentException e) {
      problems.add(Problem.error(field, e.getMessage()));
    }
  }

  /** Checks a field that, when it has no {{path}} in it, must be a Proxmox node's name. */
  static void checkNodeField(String field, String value, List<Problem> problems) {
    if (!blank(value) && !value.contains("{{") && !NODE_NAME.matcher(value.strip()).matches()) {
      problems.add(
          Problem.error(field, "Not a Proxmox node's name: letters, digits, dots and hyphens."));
    }
  }

  /** Checks a field that, when it has no {{path}} in it, must be a virtual machine ID. */
  static void checkIdField(String field, String value, List<Problem> problems) {
    if (blank(value)) {
      problems.add(Problem.error(field, "Give the ID of the virtual machine or container."));
    } else if (!value.contains("{{")) {
      try {
        long id = Long.parseLong(value.strip());
        if (id < 100 || id > 999_999_999L) {
          problems.add(Problem.error(field, "An ID is a whole number from 100 to 999999999."));
        }
      } catch (NumberFormatException e) {
        problems.add(Problem.error(field, "An ID is a whole number, or a {{path}} to one."));
      }
    }
  }

  /** A text cut to at most {@code chars} characters, for quoting a value in an error. */
  static String cut(String text, int chars) {
    if (text.length() <= chars) {
      return text;
    }
    int end = chars;
    if (Character.isHighSurrogate(text.charAt(end - 1))) {
      end--;
    }
    return text.substring(0, end) + "…";
  }
}
