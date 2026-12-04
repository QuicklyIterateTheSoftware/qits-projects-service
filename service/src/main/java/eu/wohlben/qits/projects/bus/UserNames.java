package eu.wohlben.qits.projects.bus;

import java.util.Optional;

/**
 * A principal's readable name, for the twin an event carries beside it (qits-2952, epic
 * qits-2909): {@code changedByName} beside {@code changedBy}, {@code movedByName} beside {@code
 * movedBy}, {@code authorNames} beside {@code authors}.
 *
 * <ul>
 *   <li>A person's principal is their qits-idp account id, a UUID; the name is that account's
 *       username.
 *   <li>Any other principal (an agent's or a service client's client id, {@code tok-…}, or a
 *       service's own name such as {@code qits-projects}) is already readable and is answered
 *       unchanged.
 *   <li>Empty when there is no principal, or the name cannot be had right now. The announcer leaves
 *       the twin out and publishes anyway: a missing name never stops an event.
 * </ul>
 */
public interface UserNames {

  /** No names at all: what a builder outside the application (a test's) uses. */
  UserNames NONE = principal -> Optional.empty();

  Optional<String> of(String principal);

  /** {@link #of} or null, for a record component. */
  default String orNull(String principal) {
    try {
      return of(principal).orElse(null);
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * A caller's display name made readable (qits-2952): {@code displayName} is what {@code
   * CallerDisplayName} read off the bearer, which falls back to the bare principal when the token
   * carries neither {@code name} nor {@code preferred_username} — and for a person that principal
   * is their qits-idp account id, a UUID. Such a fallback (null, blank, {@code someone}, or the
   * principal itself) is answered with {@link #orNull}'s name, and {@code displayName} only when
   * none can be had; a real name claim is kept as it is.
   */
  default String displayName(String displayName, String principal) {
    boolean fellBack =
        displayName == null
            || displayName.isBlank()
            || "someone".equals(displayName)
            || displayName.equals(principal);
    if (!fellBack || principal == null || principal.isBlank()) {
      return displayName;
    }
    String name = orNull(principal);
    return name == null ? displayName : name;
  }
}
