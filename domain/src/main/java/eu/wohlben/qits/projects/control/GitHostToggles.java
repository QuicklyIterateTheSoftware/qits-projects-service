package eu.wohlben.qits.projects.control;

/**
 * The githost switch-over toggles of epic qits-3133 (qits-3142), read from qits-toggles.
 *
 * <p>A port so the domain stays free of HTTP: the service supplies the shipped reader, and a context
 * with none reads every toggle as off. Remove with the toggles (qits-3168).
 */
public interface GitHostToggles {

  /**
   * Whether the boolean toggle {@code slug} is on now. False when it is off, when qits-toggles is
   * not configured, and when the call fails: off is always today's behaviour.
   */
  boolean on(String slug);
}
