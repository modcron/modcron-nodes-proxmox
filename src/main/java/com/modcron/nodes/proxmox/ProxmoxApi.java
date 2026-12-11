// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import com.modcron.kit.CallFailed;
import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The API of one Proxmox server, through the kit's {@link KitHttp}, so the house rules hold: a
 * change (POST, PUT, DELETE) is never sent again once it may have reached Proxmox, answers are read
 * under the node's working memory, and the token secret is blanked in every text. Reads (GET) are
 * tried again after a lost connection or a 502, 503 or 504.
 *
 * <p>The server's certificate is checked against the authorities the Modcron server trusts, or, when
 * the service names a fingerprint, only that certificate is trusted ({@link PinnedTrust}). There is
 * no way to accept any certificate.
 *
 * <p>Every failure is a {@link ProxmoxError} in words: a refused token, the privilege that is
 * missing (from Proxmox's own answer), Proxmox's message for a 500 or 595, and a certificate that is
 * not the trusted one, said before anything was sent.
 */
final class ProxmoxApi implements AutoCloseable {
  /** The service's name in errors and log lines. */
  static final String SERVICE = "Proxmox";

  /** Where Proxmox's JSON API is, under the server's address. */
  static final String API = "/api2/json";

  /** The largest answer a call reads, in bytes, unless a node says less. */
  static final long DEFAULT_ANSWER_CAP = 4L * 1024 * 1024;

  /** A call that gets no answer in this long fails. */
  static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

  static final JsonMapper JSON = JsonMapper.builder().build();

  /** Where a 403 without a privilege in it gets the privilege the node knows it needs. */
  private static final String HINT = "\u0001hint\u0001";

  private static final Pattern MISSING_PRIVILEGE =
      Pattern.compile("Permission check failed \\(([^,()]+),\\s*([^()]+)\\)");

  private final KitHttp http;
  private final ProxmoxServer settings;
  private final String serviceName;
  private final String origin;
  private final boolean pinned;
  private final boolean simulating;

  private ProxmoxApi(
      KitHttp http,
      ProxmoxServer settings,
      String serviceName,
      String origin,
      boolean pinned,
      boolean simulating) {
    this.http = http;
    this.settings = settings;
    this.serviceName = serviceName;
    this.origin = origin;
    this.pinned = pinned;
    this.simulating = simulating;
  }

  // ---------------------------------------------------------------- making a client

  /**
   * The service's settings as they are now: the server fills in its secret fields at each call, so
   * a token secret changed in the server's encrypted secrets file (which restarts no node) is seen here at once.
   *
   * @throws NodeError in words if there is no such service
   */
  static ProxmoxServer settings(NodeHost<?> host, String service) throws NodeError {
    if (service == null || service.isBlank()) {
      throw new NodeError("Choose a Proxmox server service");
    }
    ProxmoxServer s = host.service(service, ProxmoxServer.class);
    if (s == null) {
      throw new NodeError("There is no Proxmox server service named '" + service + "'");
    }
    return s;
  }

  /**
   * The server's address without a trailing slash or the API path, as it is called.
   *
   * @throws IllegalArgumentException in words if it is not an https address
   */
  static String addressOf(String address) {
    if (address == null || address.isBlank()) {
      throw new IllegalArgumentException("has no address");
    }
    String a = address.strip();
    while (a.endsWith("/")) {
      a = a.substring(0, a.length() - 1);
    }
    if (a.endsWith(API)) {
      a = a.substring(0, a.length() - API.length());
    }
    URI u;
    try {
      u = new URI(a);
    } catch (java.net.URISyntaxException e) {
      throw new IllegalArgumentException("has an address that is not valid: " + e.getReason());
    }
    String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
    if (scheme.equals("http")) {
      throw new IllegalArgumentException(
          "has an http address: only https is accepted, because the API token travels with every"
              + " call (Proxmox's own port, 8006, is https)");
    }
    if (!scheme.equals("https") || u.getHost() == null) {
      throw new IllegalArgumentException(
          "has an address that does not start with https:// and a host, such as"
              + " https://pve.example.com:8006");
    }
    if (u.getRawUserInfo() != null) {
      throw new IllegalArgumentException(
          "has a user or password in its address: give the API token in its own fields");
    }
    if (u.getRawQuery() != null || u.getRawFragment() != null
        || (u.getRawPath() != null && !u.getRawPath().isEmpty())) {
      throw new IllegalArgumentException(
          "has an address with a path, query or #: give the server alone, such as"
              + " https://pve.example.com:8006");
    }
    return a;
  }

  private static final Pattern TOKEN_ID = Pattern.compile("[^@!\\s]+@[^@!\\s]+![^@!\\s]+");

  /**
   * The words for settings a client cannot be made from, or null when they are usable. Never holds
   * the secret.
   */
  static String problem(String service, ProxmoxServer s) {
    String name = "The Proxmox server service '" + service + "' ";
    try {
      addressOf(s.address());
    } catch (IllegalArgumentException e) {
      return name + e.getMessage();
    }
    if (s.tokenId() == null || s.tokenId().isBlank()) {
      return name + "has no API token ID (user@realm!tokenname)";
    }
    if (!TOKEN_ID.matcher(s.tokenId().strip()).matches()) {
      return name
          + "has an API token ID that is not of the form user@realm!tokenname, such as"
          + " modcron@pve!flows";
    }
    if (s.tokenSecret() == null || s.tokenSecret().isBlank()) {
      return name + "has no API token secret";
    }
    if (s.tokenSecret().strip().chars().anyMatch(c -> c < 33 || c > 126)) {
      return name + "has an API token secret with spaces or odd characters in it: paste it as"
          + " Proxmox showed it";
    }
    if (s.certificateFingerprint() != null && !s.certificateFingerprint().isBlank()) {
      try {
        PinnedTrust.parse(s.certificateFingerprint());
      } catch (IllegalArgumentException e) {
        return name + "has a problem: " + e.getMessage();
      }
    }
    return null;
  }

  /**
   * The API of the server a node names.
   *
   * @param answerCap the most bytes an answer may have
   * @param tries at most this many tries a call (1: sent once, with no wait)
   * @param timeout a call that gets no answer in this long fails
   * @throws NodeError in words if there is no such service or its settings cannot be used
   */
  static ProxmoxApi of(
      NodeHost<?> host, String service, long answerCap, int tries, Duration timeout)
      throws NodeError {
    return of(host, service, settings(host, service), answerCap, tries, timeout);
  }

  static ProxmoxApi of(
      NodeHost<?> host,
      String service,
      ProxmoxServer s,
      long answerCap,
      int tries,
      Duration timeout)
      throws NodeError {
    String why = problem(service, s);
    if (why != null) {
      throw new NodeError(why);
    }
    String origin = addressOf(s.address());
    String secret = s.tokenSecret().strip();
    String token = "PVEAPIToken=" + s.tokenId().strip() + "=" + secret;
    boolean pinned = s.certificateFingerprint() != null && !s.certificateFingerprint().isBlank();
    boolean simulating = host.simulating();
    String base = origin + API;

    String name = service;
    Duration limit = timeout == null ? DEFAULT_TIMEOUT : timeout;
    // One client builds with a given number of tries: reads get the kit's tries, a change gets one
    // (see send), made when the first change comes.
    java.util.function.IntFunction<KitHttp> make =
        n -> {
          KitHttp.Builder kit;
          if (pinned) {
            HttpClient.Builder client =
                host.httpClient().sslContext(PinnedTrust.of(s.certificateFingerprint()).context());
            kit = KitHttp.of(host, client, base);
          } else {
            kit = KitHttp.of(host, base);
          }
          kit.service(SERVICE)
              .secret(secret)
              .secretHeader("Authorization", token)
              .header("Accept", "application/json")
              .timeout(limit)
              .answerCap(answerCap)
              .errorWords((status, answer) -> words(name, status, answer));
          kit.maxTries(Math.max(1, Math.min(KitHttp.MAX_TRIES, n)));
          return kit.build();
        };
    KitHttp reads;
    try {
      reads = make.apply(tries);
    } catch (IllegalArgumentException e) {
      throw new NodeError(
          "The Proxmox server service '" + service + "' has an address that cannot be used: "
              + e.getMessage());
    }
    return new ProxmoxApi(reads, s, service, origin, pinned, simulating);
  }

  /** Whether this client was made from these settings of the service. */
  boolean uses(ProxmoxServer now) {
    return settings.equals(now);
  }

  /** Whether the node is simulated: only reads are made, and each is tried once. */
  boolean simulating() {
    return simulating;
  }

  /** The server's address as it is called, such as {@code https://pve.example.com:8006}. */
  String origin() {
    return origin;
  }

  /** The text with the token secret blanked. */
  String scrub(String text) {
    return http.scrub(text);
  }

  // ---------------------------------------------------------------- calls

  /**
   * A read: tried again after a lost connection or a 502, 503 or 504.
   *
   * @param needs the privilege the call needs, for a refusal that does not say (may be null)
   * @return Proxmox's {@code data}
   */
  JsonNode get(String path, Map<String, String> query, String needs) throws ProxmoxError {
    KitRequest r = KitRequest.get(path);
    if (query != null) {
      query.forEach(r::query);
    }
    return call(r, needs, null);
  }

  /**
   * A call with parameters: those of a GET or DELETE go in the query, those of a POST or PUT in a
   * form body (as Proxmox's own documentation shows). A POST, PUT or DELETE is never sent again once
   * it may have reached Proxmox.
   *
   * @param timeout this call's time limit, or null for the client's
   * @return Proxmox's {@code data}
   */
  JsonNode send(
      String method, String path, Map<String, String> params, String needs, Duration timeout)
      throws ProxmoxError {
    KitRequest r = KitRequest.method(method, path);
    if (params != null && !params.isEmpty()) {
      if (method.equals("POST") || method.equals("PUT")) {
        r.body(form(params).getBytes(StandardCharsets.UTF_8), "application/x-www-form-urlencoded");
      } else {
        params.forEach(r::query);
      }
    }
    return call(r, needs, timeout);
  }

  static String form(Map<String, String> params) {
    StringBuilder b = new StringBuilder();
    params.forEach(
        (k, v) -> {
          if (v == null) {
            return;
          }
          if (!b.isEmpty()) {
            b.append('&');
          }
          b.append(URLEncoder.encode(k, StandardCharsets.UTF_8))
              .append('=')
              .append(URLEncoder.encode(v, StandardCharsets.UTF_8));
        });
    return b.toString();
  }

  private JsonNode call(KitRequest r, String needs, Duration timeout) throws ProxmoxError {
    if (timeout != null) {
      r.timeout(timeout);
    }
    // Anything but a read is a change: the kit sends only GET and HEAD again once a request may
    // have reached the service.
    boolean change = !r.method().equals("GET");
    try (KitAnswer a = http.send(r)) {
      JsonNode body = a.json();
      return body.path("data");
    } catch (CallFailed f) {
      throw translate(f, change, needs);
    } catch (ProxmoxError e) {
      throw e;
    } catch (NodeError e) {
      throw new ProxmoxError(scrub(e.getMessage()), CallFailed.Kind.REFUSED, 0, false);
    } catch (RuntimeException e) {
      // The answer could not be read (no working memory for it now, say) after the call was sent.
      String why = scrub(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
      if (!change) {
        throw new ProxmoxError(
            "The answer from Proxmox could not be read: " + why, CallFailed.Kind.NO_ANSWER, 0, false);
      }
      throw new ProxmoxError(
          "The answer from Proxmox could not be read ("
              + why
              + "): the request had been sent, so it may or may not have been carried out (it was"
              + " not repeated)",
          CallFailed.Kind.NO_ANSWER,
          0,
          true);
    }
  }

  private ProxmoxError translate(CallFailed f, boolean change, String needs) {
    String what = f.getMessage();
    if (f.kind() == CallFailed.Kind.CERTIFICATE) {
      return certificate(what);
    }
    String text = what.replace(HINT, needs == null ? "" : " (" + needs + ")");
    boolean noClearAnswer =
        f.kind() == CallFailed.Kind.NOT_JSON
            || f.kind() == CallFailed.Kind.TOO_LARGE
            || f.kind() == CallFailed.Kind.NO_ANSWER
            || f.kind() == CallFailed.Kind.UNAVAILABLE;
    if (change && !f.mayHaveBeenCarriedOut() && noClearAnswer) {
      return new ProxmoxError(
          text
              + ". The request had been sent: it may or may not have been carried out (it was not"
              + " repeated)",
          f.kind(),
          f.status(),
          true);
    }
    return new ProxmoxError(text, f.kind(), f.status(), f.mayHaveBeenCarriedOut());
  }

  /** A certificate that was not accepted: nothing of the request was sent. */
  private ProxmoxError certificate(String kitWords) {
    String reason = reasonOf(kitWords);
    String text;
    if (pinned) {
      text =
          "The Proxmox server at "
              + origin
              + " did not present the certificate the service '"
              + serviceName
              + "' trusts: "
              + reason
              + ". If the server's certificate was renewed or replaced, copy its new fingerprint"
              + " from Proxmox (the node's System, Certificates, pve-ssl.pem) into the service's"
              + " Trusted certificate fingerprint. If you do not know that it was, someone may be"
              + " intercepting the connection: leave the fingerprint as it is until you do."
              + " Nothing was sent";
    } else {
      text =
          "Modcron does not trust the certificate of the Proxmox server at "
              + origin
              + ": "
              + reason
              + ". Proxmox servers usually have a self-signed certificate: copy its SHA-256"
              + " fingerprint from Proxmox (the node's System, Certificates, pve-ssl.pem,"
              + " Fingerprint) into the service '"
              + serviceName
              + "' under Trusted certificate fingerprint. (A certificate signed by an authority"
              + " of your own can instead be trusted by every node of the Modcron server: see"
              + " modcron.tls.extra-certificates.) Nothing was sent";
    }
    return new ProxmoxError(scrub(text), CallFailed.Kind.UNREACHABLE, 0, false);
  }

  /**
   * The reason of a refused certificate, from the kit's words. Our own trust manager's words (the
   * fingerprints) are kept whole; the rest are put in plain terms.
   */
  static String reasonOf(String kitWords) {
    String r = kitWords;
    int own = r.indexOf("the server presented");
    if (own >= 0) {
      r = r.substring(own);
      int end = r.indexOf("(nothing was sent");
      if (end >= 0) {
        r = r.substring(0, end);
      }
      r = r.strip();
      while (r.endsWith(")")) {
        r = r.substring(0, r.length() - 1).strip();
      }
      return r.length() > 700 ? r.substring(0, 700) + "…" : r;
    }
    String lower = r.toLowerCase(Locale.ROOT);
    if (lower.contains("unable to find valid certification path")
        || lower.contains("is not one this server trusts")
        || lower.contains("which this server does not trust")
        || lower.contains("not trusted")) {
      return "its certificate is not signed by an authority the Modcron server trusts";
    }
    if (lower.contains("no subject alternative names") || lower.contains("no name matching")) {
      return "its certificate is not for the name or address used";
    }
    if (lower.contains("notafter") || lower.contains("expired")) {
      return "its certificate has expired";
    }
    return "its certificate is not trusted or does not match its address";
  }

  // ---------------------------------------------------------------- Proxmox's own words

  /**
   * An error answer in Proxmox's words, for the kit ({@code errorWords}): what each refusal means
   * and what to do, with Proxmox's message and the parameters it names. The missing privilege of a
   * 403 is read from Proxmox's {@code Permission check failed (/vms/100, VM.PowerMgmt)}.
   */
  static String words(String service, int status, String answer) {
    String detail = detail(answer);
    String said = detail.isEmpty() ? "" : ": " + detail;
    switch (status) {
      case 401:
        return "Proxmox answered 401: it does not accept the API token. Check the token ID and"
            + " secret of the service '"
            + service
            + "', that the token still exists and has not expired, and that its user is enabled"
            + said;
      case 403:
        {
          Matcher m = MISSING_PRIVILEGE.matcher(answer == null ? "" : answer.replace("\\n", " "));
          if (m.find()) {
            return "Proxmox answered 403: the API token may not do this. The privilege "
                + m.group(2).strip()
                + " is missing on "
                + m.group(1).strip()
                + " (Proxmox: Permission check failed). Give the token that privilege under"
                + " Datacenter, Permissions: a token made with privilege separation needs the"
                + " permission for itself, not only for its user";
          }
          return "Proxmox answered 403: the API token may not do this, and Proxmox did not say"
              + " which privilege is missing"
              + HINT
              + said
              + ". Give the token the privilege under Datacenter, Permissions: a token made with"
              + " privilege separation needs the permission for itself, not only for its user";
        }
      case 500:
        return "Proxmox could not do it (500)" + (said.isEmpty() ? ": it gave no reason" : said);
      case 501:
        return "Proxmox does not have this API path or method (501)" + said;
      case 595:
        return "Proxmox could not reach the node this belongs to (595)"
            + said
            + ". That Proxmox node may be down, or not reachable from the one answering";
      default:
        if (detail.isEmpty()) {
          return null; // the kit's own words, quoting the answer
        }
        return "Proxmox answered " + status + said;
    }
  }

  /** Proxmox's {@code message} and the parameters it names in {@code errors}, or "". */
  static String detail(String answer) {
    if (answer == null || !answer.strip().startsWith("{")) {
      return "";
    }
    try {
      JsonNode e = JSON.readTree(answer);
      StringBuilder b = new StringBuilder(e.path("message").asString("").strip());
      JsonNode errors = e.path("errors");
      if (errors.isObject()) {
        errors
            .properties()
            .forEach(
                p -> {
                  if (!b.isEmpty()) {
                    b.append("; ");
                  }
                  b.append(p.getKey()).append(": ").append(p.getValue().asString("").strip());
                });
      }
      return b.toString();
    } catch (RuntimeException notJson) {
      return "";
    }
  }

  @Override
  public void close() {
    http.close();
  }
}
