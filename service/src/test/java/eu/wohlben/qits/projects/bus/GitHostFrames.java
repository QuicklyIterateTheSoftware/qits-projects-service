package eu.wohlben.qits.projects.bus;

import eu.wohlben.qits.eventstream.control.CanonicalJson;
import eu.wohlben.qits.eventstream.control.EventFrame;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * A git host push event as it arrives: its fields canonicalized by the real {@code CanonicalJson},
 * so the payload is byte for byte what qits-events stores, under the wire name. The fields are the
 * git host's (README of qits-githost-service, "Events"); this service keeps no record of them.
 */
final class GitHostFrames {

  private GitHostFrames() {}

  static EventFrame frame(String name, Instant occurredAt, Map<String, Object> fields) {
    return new EventFrame(
        UUID.randomUUID().toString(),
        name,
        occurredAt,
        CanonicalJson.canonicalize(fields),
        null,
        null,
        null);
  }

  /** A field map in the order given; null values are dropped, as the canonical form drops them. */
  static Map<String, Object> fields(Object... keysAndValues) {
    Map<String, Object> fields = new LinkedHashMap<>();
    for (int i = 0; i < keysAndValues.length; i += 2) {
      if (keysAndValues[i + 1] != null) {
        fields.put((String) keysAndValues[i], keysAndValues[i + 1]);
      }
    }
    return fields;
  }
}
