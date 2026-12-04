package eu.wohlben.qits.projects.bus;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.entities.control.AssigneeChange;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * A person whose bearer carries neither {@code name} nor {@code preferred_username} is named by
 * their qits-idp username, never their bare account id (qits-2952): {@code
 * EntityCommented.authorName} once read {@code ab9c11c9-…} live beside a resolved {@code
 * changedByName}, and {@code EntityAssigned.changedByName} takes the same display-name rule.
 */
class PersonDisplayNameTest {

  private static final String PERSON = "ab9c11c9-c970-4068-9016-fdba1978eb04";

  private static final UserNames NAMES =
      principal ->
          Optional.ofNullable(
              Map.of(PERSON, "wohlben", "tok-desk", "tok-desk").get(principal));

  @Test
  void aFallbackToAPersonsAccountIdIsTheirUsername() {
    assertEquals("wohlben", NAMES.displayName(PERSON, PERSON));
    assertEquals("wohlben", NAMES.displayName(null, PERSON));
    assertEquals("wohlben", NAMES.displayName("someone", PERSON));
  }

  @Test
  void aNameClaimIsKept() {
    assertEquals("Ada Lovelace", NAMES.displayName("Ada Lovelace", PERSON));
    assertEquals("qits-12's agent", NAMES.displayName("qits-12's agent", "tok-desk"));
  }

  @Test
  void noNameToBeHadKeepsWhatThereWas() {
    assertEquals(PERSON, UserNames.NONE.displayName(PERSON, PERSON));
    assertEquals("tok-desk", NAMES.displayName("tok-desk", "tok-desk"));
    assertEquals(null, NAMES.displayName(null, null));
  }

  @Test
  void anAssignmentByAPersonNamesThemByUsername() {
    AssigneeChange change =
        new AssigneeChange(
            "e-1",
            "p-1",
            null,
            7L,
            "qits-7",
            "Title",
            "READY_FOR_DEV",
            "developer",
            null,
            false,
            PERSON,
            PERSON,
            Instant.parse("2026-12-04T07:00:00Z"));
    assertEquals("wohlben", EntityAssignAnnouncer.event(change, NAMES).changedByName());
    assertEquals(PERSON, EntityAssignAnnouncer.event(change).changedByName());
  }
}
