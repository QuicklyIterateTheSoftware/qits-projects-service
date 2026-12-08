package eu.wohlben.qits.entities.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.entities.control.ArchetypeRegistryDocument;
import eu.wohlben.qits.entities.control.ArchetypeViolation;
import eu.wohlben.qits.entities.control.AuditService;
import eu.wohlben.qits.entities.control.DropOutcome;
import eu.wohlben.qits.entities.control.Archetypes;
import eu.wohlben.qits.entities.control.EntityCatalogService;
import eu.wohlben.qits.entities.control.EntityCommentService;
import eu.wohlben.qits.entities.control.EntityPriorityService;
import eu.wohlben.qits.entities.control.EntityProperty;
import eu.wohlben.qits.entities.control.BacklogOrder;
import eu.wohlben.qits.entities.control.EntitySummary;
import eu.wohlben.qits.entities.control.Takeable;
import eu.wohlben.qits.entities.control.EntityTransition;
import eu.wohlben.qits.entities.control.EntityTransitionService;
import eu.wohlben.qits.entities.control.EntityWrite;
import eu.wohlben.qits.entities.control.Mover;
import eu.wohlben.qits.entities.control.NeedRef;
import eu.wohlben.qits.entities.control.NeedService;
import eu.wohlben.qits.entities.control.Nested;
import eu.wohlben.qits.entities.control.SiblingPriorities;
import eu.wohlben.qits.entities.control.TransitionGate;
import eu.wohlben.qits.entities.control.TransitionedEntity;
import eu.wohlben.qits.entities.control.WorkEntityService;
import eu.wohlben.qits.entities.dto.AuditEntryDto;
import eu.wohlben.qits.entities.dto.CommentDto;
import eu.wohlben.qits.entities.entity.AuditEntityType;
import eu.wohlben.qits.entities.entity.AuditEntry;
import eu.wohlben.qits.entities.entity.Archetype;
import eu.wohlben.qits.entities.entity.EntityComment;
import eu.wohlben.qits.entities.entity.EntityStatus;
import eu.wohlben.qits.entities.entity.WorkEntity;
import eu.wohlben.qits.entities.entity.WorkOutcome;
import eu.wohlben.qits.entities.entity.WorkTag;
import eu.wohlben.qits.entities.error.BadRequestException;
import eu.wohlben.qits.entities.error.ConflictException;
import eu.wohlben.qits.entities.error.ForbiddenException;
import eu.wohlben.qits.entities.error.NotFoundException;
import eu.wohlben.qits.entities.mapper.AuditEntryMapper;
import eu.wohlben.qits.entities.mapper.EntityCommentMapper;
import eu.wohlben.qits.projects.api.CommentTurns;
import eu.wohlben.qits.projects.api.EntityBlocks;
import eu.wohlben.qits.projects.api.PhaseAdvance;
import eu.wohlben.qits.projects.api.ProjectChangeHint;
import eu.wohlben.qits.projects.api.ProjectChangePublisher;
import eu.wohlben.qits.projects.api.QualifiedEntityIds;
import eu.wohlben.qits.projects.bus.EntityCommentAnnouncer;
import eu.wohlben.qits.projects.control.ProjectService;
import eu.wohlben.qits.projects.control.RepositoryService;
import eu.wohlben.qits.projects.entitieshost.EntityIdResolver;
import eu.wohlben.qits.projects.entity.Repository;
import eu.wohlben.qits.projects.refinementhost.EntityResolutions;
import eu.wohlben.qits.projects.security.AgentAccess;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.jboss.logging.Logger;

/**
 * <b>The generic work-entity doors</b> (qits-969): every rule behind the archetype-free {@code /work}
 * family addressed by qualified id ({@code Work*Controller}, {@code ProjectWorkController}). They
 * were moved here verbatim from the {@code /entities} and per-archetype controllers, which epic
 * qits-965 deleted in its phase 3 (qits-976). Nothing here names a controller class.
 *
 * <p><b>Ids in bodies.</b> Every entity id a body carries — the transition map's keys, a transition
 * entry's {@code parent} and {@code supersededBy}, a need's {@code item}, an issue's {@code
 * relatedTo} — may be a qualified id ({@code qits-7}) as well as a UUID ({@link #toIds}).
 *
 * <p>Nothing here fires inside a write's retried body: every hint goes out after the service
 * returns, as each controller fired it before.
 */
@ApplicationScoped
public class WorkEntityDoors {

  /** The wire name of an issue's related item (qits-1819). */
  private static final String RELATED_TO = "relatedTo";

  private static final Logger LOG = Logger.getLogger(WorkEntityDoors.class);

  /** The wire name of an item's assignee. */
  private static final String ASSIGNEE = "assignee";

  /** RFC 7396's media type. Plain {@code application/json} is accepted beside it. */
  public static final String MERGE_PATCH_JSON = "application/merge-patch+json";

  /** The properties a patch refuses, each with the door to use instead. */
  private static final Map<String, String> MOVES =
      Map.of(
          "status", "a lifecycle move — POST /projects/api/work/{qualifiedId}/status",
          "archetype",
              "a reshape — state it through PUT /projects/api/work/{qualifiedId} or POST"
                  + " /projects/api/work/transition",
          "membership",
              "a reparent — state it through PUT /projects/api/work/{qualifiedId} or POST"
                  + " /projects/api/work/transition",
          "supersededBy",
              "stated with a drop — POST /projects/api/work/{qualifiedId}/status with target"
                  + " DROPPED, an outcome and supersededBy — or through PUT"
                  + " /projects/api/work/{qualifiedId} or POST /projects/api/work/transition",
          "outcome",
              "stated with a drop — POST /projects/api/work/{qualifiedId}/status with target"
                  + " DROPPED and an outcome",
          "blocked", "the block — set it through POST /projects/api/work/{qualifiedId}/blocked");

  /** What the server writes on an entity and a patch never does. */
  private static final List<String> SERVER_OWNED = List.of("slug", "createdBy");

  /** What the server writes on a comment and a patch names only to be refused. */
  private static final List<String> COMMENT_SERVER_OWNED =
      List.of(
          "id", "entityId", "author", "authorAgentOf", "createdAt", "updatedAt", "editable");

  /**
   * The editable properties, as {@code EntityTransition} spells them, and their registry slot — read
   * off {@link EntityWireProperties}, the table the published update schema is built from, so the
   * schema a client is handed and the names the patch accepts are one list (qits-548).
   */
  private static final Map<String, EntityProperty> EDITABLE = EntityWireProperties.editable();

  /**
   * Editable, but with no clear flag behind them: every kind that permits one requires it. The
   * table's {@code clearable} column, which is also what types these as non-nullable in the schema.
   */
  private static final List<String> NOT_CLEARABLE = EntityWireProperties.notClearable();

  @Inject WorkEntityService entities;

  @Inject EntityCatalogService catalog;

  @Inject EntityTransitionService transitions;

  @Inject EntityCommentService comments;

  @Inject EntityCommentMapper commentMapper;

  @Inject EntityIdResolver ids;

  @Inject RepositoryService repositories;

  @Inject ProjectChangePublisher publisher;

  @Inject EpicsTopicHints epicHints;

  @Inject TicketsTopicHints ticketHints;

  @Inject QualifiedEntityIds qualifiedIds;

  /** Reads a transition entry off its body, once the retired sibling edge is refused. */
  @Inject ObjectMapper json;

  /** What a work item needs (qits-1903): written by the create and the patch, put on every read. */
  @Inject NeedService workNeeds;

  /** The drop door's write (qits-753). */
  @Inject EntityPriorityService priorities;

  /** The project slug a drop's answer qualifies its ids with. */
  @Inject ProjectService projects;

  /**
   * The only way a door moves a lifecycle: discards a refinement a resolving move would strand, the
   * one a delete would (qits-3219), and those the bulk transition and the PUT resolve (qits-3441).
   */
  @Inject EntityResolutions resolutions;

  /** The next phase after a move, delivered outside the move's transaction. */
  @Inject PhaseAdvance phaseAdvance;

  /** Who is moving, as qits-891's person check says (qits-887) — see {@link EntityMovers}. */
  @Inject EntityMovers movers;

  @Inject EntityBlocks blocks;

  @Inject AuditService audits;

  @Inject AuditEntryMapper auditMapper;

  /** Every quality gate (qits-887), so each served move names the gates it has to pass. */
  @Inject Instance<TransitionGate> gates;

  /**
   * The work item the caller's agent works on (qits-1448), asked once when an agent comments; the
   * assignment's writer name reads the same answer (qits-2518).
   */
  @Inject CallerAgents callerAgents;

  /** A comment through the door tells the item's agent (qits-1448), off the request thread. */
  @Inject CommentTurns commentTurns;

  /** Tells the bus a comment was written, so a comment to {@code @desk} can wake the desk (qits-1660). */
  @Inject EntityCommentAnnouncer commented;

  // --- read ------------------------------------------------------------------------------------

  /**
   * The row in the merged shape, qualified, with what it needs (qits-1903) — the shape {@link
   * #patch} answers too (qits-1965).
   */
  public TransitionedEntity read(WorkEntity row) {
    TransitionedEntity found = catalog.byIds(List.of(row.id)).get(row.id);
    return found == null
        ? null
        : qualifiedIds.qualify(found.withNeeds(workNeeds.ofEntity(row.id)));
  }

  // --- create ----------------------------------------------------------------------------------

  /**
   * A new row of any archetype from one body shape — see {@code POST /work} for the wire. The order
   * is the entity doors': the placement (404), the binding (403), the body (400), the write.
   */
  public TransitionedEntity create(SecurityIdentity identity, JsonNode body) {
    if (body == null || !body.isObject()) {
      throw new BadRequestException("a create must be a JSON object");
    }
    Archetype archetype = archetypeOf(body.get("archetype"));
    // Only the desk files an issue (qits-1819), and a platform service (qits-2803: qits-deployments
    // files one for a held deploy): before the placement, so no caller learns more.
    if (archetype == Archetype.ISSUE && !isDeskCaller(identity) && !isPlatformService(identity)) {
      throw new ForbiddenException(
          "Only the delivery desk or a platform service (qits:system) creates an issue.");
    }

    // The placement, resolved before anything is judged: its 404, then the binding's 403.
    String projectId = null;
    String under = null;
    WorkEntity parent = null;
    if (Archetypes.mayBeRoot(archetype)) {
      String project = text(body, EntitySchemas.PROJECT);
      if (project != null && !project.isBlank()) {
        projectId = ids.resolveProject(project).id;
        under = projectId;
      }
    } else {
      String named = text(body, EntitySchemas.PARENT);
      if (named != null && !named.isBlank()) {
        parent = ids.resolve(named);
        projectId = parent.projectId;
        under = parent.id;
      }
    }
    if (projectId != null) {
      EntitiesAgentAccess.requireProject(identity, projectId);
    }
    // Linking work to an idea is an idea write (qits-1790): a plain agent is refused, before any
    // complaint about the body and before anything is written.
    if (namesIdea(body.get(EntitySchemas.INSPIRED_BY))) {
      EntitiesAgentAccess.requireIdeaWriter(identity);
    }

    List<String> refused = new ArrayList<>(EntitySchemas.createRefusals(archetype, body));
    // What the new item needs (qits-1903): judged once its shape passed, against the project the
    // placement named. A new item is needed by nothing, so it closes no cycle.
    List<NeedService.Stated> needs = null;
    if (EntityWireProperties.hasNeeds(archetype)
        && EntitySchemas.needsShapeRefusals(body.get(EntityWireProperties.NEEDS)).isEmpty()) {
      needs = stated(EntitySchemas.needs(body.get(EntityWireProperties.NEEDS)));
      if (needs != null && projectId != null) {
        refused.addAll(workNeeds.refusals(projectId, null, needs, renderIn(projectId)));
      }
    }
    Archetype parentKind = WorkEntityService.parentKindOf(archetype);
    if (parent != null && parent.archetype != parentKind) {
      refused.add(
          "a "
              + archetype
              + "'s parent must be "
              + (parentKind == Archetype.EPIC ? "an " : "a ")
              + parentKind
              + ": "
              + text(body, EntitySchemas.PARENT)
              + " is a "
              + parent.archetype);
    }
    if (!refused.isEmpty()) {
      throw new BadRequestException(String.join("; ", refused));
    }

    EntityWrite write =
        new EntityWrite(
            text(body, "title"),
            text(body, "description"),
            false,
            text(body, "impetus"),
            false,
            text(body, "ticketType"),
            text(body, "assignee"),
            false,
            text(body, "repositoryId"),
            null,
            false,
            null,
            EntitySchemas.strings(body.get("acceptanceCriteria")).orElse(null),
            text(body, EntitySchemas.INSPIRED_BY),
            false)
            .withTags(EntitySchemas.tags(body.get(EntityWireProperties.TAGS)))
            .withRelatedTo(entityId(text(body, RELATED_TO)), false)
            .withErrorIssue(text(body, EntityWireProperties.ERROR_ISSUE), false);
    requireRepositoryIn(write.repositoryId(), projectId);

    Nested created = entities.create(archetype, under, write, EntitiesPrincipal.changedBy(identity));
    String id = created.entity().id;
    if (needs != null && !needs.isEmpty()) {
      workNeeds.replace(id, needs);
    }
    publisher.fire(projectId, ProjectChangeHint.Topic.of(archetype));
    return qualifiedIds.qualify(catalog.byIds(List.of(id)).get(id));
  }

  /** The body's archetype, or a 400 naming what is wrong with it. */
  private static Archetype archetypeOf(JsonNode value) {
    if (value == null || value.isNull() || !value.isTextual() || value.textValue().isBlank()) {
      throw new BadRequestException(
          "archetype is required: EPIC, TICKET, FEATURE, TASK or ISSUE");
    }
    try {
      return Archetype.valueOf(value.textValue().trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new BadRequestException("Unknown archetype: " + value.textValue());
    }
  }

  /** True when a create's {@code inspiredBy} names something: present, not null, not blank text. */
  private static boolean namesIdea(JsonNode value) {
    return value != null
        && !value.isNull()
        && !(value.isTextual() && value.textValue().isBlank());
  }

  /** The property's value when it was sent as text; null when absent, null or not text. */
  private static String text(JsonNode body, String name) {
    JsonNode value = body.get(name);
    return value == null || !value.isTextual() ? null : value.textValue();
  }

  // --- patch -----------------------------------------------------------------------------------

  /**
   * Applies a merge patch to the entity {@code id} (a UUID) and answers it as it now stands, with
   * what it needs, in the shape {@link #read} answers (qits-1965). The order is the refusal order:
   * the id (404), the binding (403), the body (400), the write.
   */
  public TransitionedEntity patch(SecurityIdentity identity, String id, JsonNode body) {
    TransitionedEntity current = catalog.byIds(List.of(id)).get(id);
    if (current == null) {
      throw new NotFoundException("Entity not found: " + id);
    }
    EntitiesAgentAccess.requireProject(identity, current.projectId());
    if (current.archetype() == Archetype.ISSUE
        && !isDeskCaller(identity)
        && !identity.hasRole(AgentAccess.ADMIN_ROLE)) {
      throw new ForbiddenException("Only the delivery desk or a person edits an issue.");
    }
    // A patch naming inspiredBy at all — a value or null — writes the work's idea link, an idea
    // write (qits-1790): a plain agent is refused before the body is judged or anything written.
    if (body != null && body.isObject() && body.has(EntitySchemas.INSPIRED_BY)) {
      EntitiesAgentAccess.requireIdeaWriter(identity);
    }
    if (body != null && body.isObject() && body.has(ASSIGNEE)) {
      refuseAnotherHoldersItem(identity, current);
    }

    // What the item needs (qits-1903), judged with the rest of the patch so one 400 lists every
    // complaint: the shape in readPatch, what each entry names here.
    List<NeedService.Stated> needs = null;
    List<String> needRefusals = List.of();
    JsonNode stated =
        body != null && body.isObject() ? body.get(EntityWireProperties.NEEDS) : null;
    if (stated != null
        && EntityWireProperties.hasNeeds(current.archetype())
        && EntitySchemas.needsShapeRefusals(stated).isEmpty()) {
      needs = stated(EntitySchemas.needs(stated));
      needRefusals =
          workNeeds.refusals(current.projectId(), id, needs, renderIn(current.projectId()));
    }

    // An issue's related item may be named by its qualified id as well as its UUID.
    EntityWrite write = readPatch(current, body, this::entityId, needRefusals);
    requireRepositoryIn(write.repositoryId(), current.projectId());
    String changedBy = EntitiesPrincipal.changedBy(identity);
    if (needs != null && body.size() == 1) {
      // Only the needs: they are neither scope nor a marker, so no freeze and no status refuses
      // them (qits-1903) — and the empty entity write a lone needs would make counts as scope. The
      // row is still touched, in the needs' own transaction: updatedAt moves and the audit says
      // who changed them (qits-1965).
      WorkEntity touched = entities.replaceNeeds(current.archetype(), id, needs, changedBy);
      epicHints.fire(current.projectId());
      ticketHints.fire(current.projectId());
      resumeIfReleased(id, changedBy);
      return answered(touched, current);
    }
    Nested updated = entities.update(current.archetype(), id, write, changedBy);
    if (needs != null) {
      workNeeds.replace(id, needs);
    }
    if (current.archetype() == Archetype.TASK && write.implementingAt() != null) {
      // The rest of what mark_task_implementing does (qits-1174): the feature stamped the first
      // time, and an epic still READY_FOR_DEV moved to IMPLEMENTING. The task itself is already
      // stamped and moved by the write above, so this leaves it as it is.
      entities.markImplementing(id, write.implementingAt(), changedBy);
    }

    // After the write and outside it, as the transition door fires them: its body is retried.
    epicHints.fire(current.projectId());
    ticketHints.fire(current.projectId());
    if (needs != null) {
      resumeIfReleased(id, changedBy);
    }
    return answered(updated.entity(), current);
  }

  /**
   * <b>A project agent takes only unassigned work</b> (qits-2672, epic qits-2521): a long-running
   * project agent's write of {@code assignee} — another name, or null to clear it — on an item
   * already assigned to a name that is not its own is a 409, before the body is judged or anything
   * written. A patch writes it when it names {@code assignee} at all; a PUT and a transition entry
   * when the assignee they state differs from the one the row holds (qits-3422). A person, the desk
   * and every other machine keep the write as it was.
   */
  private void refuseAnotherHoldersItem(SecurityIdentity identity, TransitionedEntity current) {
    if (!EntityMovers.isProjectAgent(identity)) {
      return;
    }
    String holder = current.assignee();
    if (holder == null || holder.isBlank()) {
      return;
    }
    if (holder.equals(movers.projectAgentName(identity, current.projectId()).orElse(null))) {
      return;
    }
    String slug = projects.slugsByIds(Set.of(current.projectId())).get(current.projectId());
    String named =
        slug == null ? current.id() : QualifiedEntityIds.render(slug, current.number());
    throw new ConflictException(
        named + " is assigned to " + holder + "; a project agent takes only unassigned work");
  }

  /**
   * <b>A needs write that leaves none unmet resumes the run they held</b> (qits-2026): after the
   * write committed and outside it, the row is handed to {@link PhaseAdvance#resumeHeld}, which
   * re-reads it and its needs and does nothing unless it is a pre-approved FLOW run held at REFINED
   * — then it schedules it on its pre-approval, as {@code changedBy} where the pre-approval names
   * nobody, and hands implement on. Never throws: the write is already answered for.
   */
  private void resumeIfReleased(String id, String changedBy) {
    try {
      phaseAdvance.resumeHeld(id, changedBy);
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not resume the run of %s after its needs were written", id);
    }
  }

  /**
   * A patch's answer: the row the write handed back, never a re-read — see {@link
   * TransitionedEntity#edited} for why a re-read in this request answers the row as it was — with
   * what it needs, as {@code GET /work/{q}} answers it (qits-1965). The needs are read after the
   * write committed, in a transaction of their own ({@link NeedService#ofEntity}), so they are the
   * new set.
   */
  private TransitionedEntity answered(WorkEntity written, TransitionedEntity before) {
    return qualifiedIds.qualify(
        TransitionedEntity.edited(written, before).withNeeds(workNeeds.ofEntity(written.id)));
  }

  /**
   * A body's needs as the need service judges them (qits-1903): each item resolved to its UUID
   * where it names an entity (a qualified id or a UUID), else handed on as written, for the
   * service's "not a work item of this project". Null for a body that names no needs.
   */
  private List<NeedService.Stated> stated(List<EntitySchemas.NeedEntry> entries) {
    if (entries == null) {
      return null;
    }
    List<NeedService.Stated> stated = new ArrayList<>(entries.size());
    for (EntitySchemas.NeedEntry entry : entries) {
      String item = entry.item();
      String resolved = null;
      if (item != null && !item.isBlank()) {
        try {
          resolved = ids.resolve(item.trim()).id;
        } catch (NotFoundException unknown) {
          resolved = null;
        }
      }
      stated.add(new NeedService.Stated(item, resolved, entry.status()));
    }
    return stated;
  }

  /** How a cycle names the items of {@code projectId}: their qualified ids, else the number. */
  private java.util.function.LongFunction<String> renderIn(String projectId) {
    String slug = projects.slugsByIds(Set.of(projectId)).get(projectId);
    return number -> slug == null ? String.valueOf(number) : QualifiedEntityIds.render(slug, number);
  }

  // --- the drop door (qits-753) -----------------------------------------------------------------

  /**
   * Moves {@code row} directly above or below one of its siblings — exactly one of {@code above} and
   * {@code below}, each a qualified id or a UUID — and answers every sibling the drop renumbered,
   * in order, qualified. The order is the refusal order: the binding (403), the body and the
   * anchor (400 — both or neither named, an anchor naming nothing), then {@link
   * EntityPriorityService}'s own (400 for an issue or an anchor that is not an open sibling, 409
   * for a closed item). The hints go out after the write and outside it, as the patch's do.
   */
  public WorkPriorities reprioritize(
      SecurityIdentity identity, WorkEntity row, String above, String below) {
    EntitiesAgentAccess.requireProject(identity, row.projectId);
    boolean hasAbove = above != null && !above.isBlank();
    boolean hasBelow = below != null && !below.isBlank();
    if (hasAbove == hasBelow) {
      throw new BadRequestException(
          "a reprioritize names exactly one anchor: {\"above\": <id>} or {\"below\": <id>}");
    }
    String named = hasAbove ? above.trim() : below.trim();
    WorkEntity anchor;
    try {
      anchor = ids.resolve(named);
    } catch (NotFoundException e) {
      throw new BadRequestException("The anchor names no entity: " + named);
    }
    List<EntityPriorityService.Ranked> ranked =
        priorities.reprioritize(
            row.id,
            anchor.id,
            hasAbove ? SiblingPriorities.Placement.ABOVE : SiblingPriorities.Placement.BELOW);

    epicHints.fire(row.projectId);
    ticketHints.fire(row.projectId);
    String slug = projects.slugsByIds(Set.of(row.projectId)).get(row.projectId);
    List<WorkPriorities.WorkPriority> items = new ArrayList<>(ranked.size());
    for (EntityPriorityService.Ranked entry : ranked) {
      items.add(
          new WorkPriorities.WorkPriority(
              slug == null ? entry.id() : QualifiedEntityIds.render(slug, entry.number()),
              entry.priority()));
    }
    return new WorkPriorities(List.copyOf(items));
  }

  /** A task's repository must be in the entity's project — a task must not bind a repository from an unrelated project. */
  private void requireRepositoryIn(String repositoryId, String projectId) {
    if (repositoryId == null) {
      return;
    }
    Repository repo = repositories.get(repositoryId); // 404 if absent
    if (repo.project == null || !Objects.equals(projectId, repo.project.id)) {
      throw new BadRequestException(
          "Repository " + repositoryId + " is not in this entity's project");
    }
  }

  /**
   * The body as an {@link EntityWrite} for {@code current}'s archetype, or one 400 carrying every
   * complaint about it.
   */
  private static EntityWrite readPatch(
      TransitionedEntity current,
      JsonNode body,
      UnaryOperator<String> toId,
      List<String> needRefusals) {
    if (body == null || !body.isObject()) {
      throw new BadRequestException("a merge patch must be a JSON object");
    }
    if (body.isEmpty()) {
      throw new BadRequestException("a merge patch must name at least one property");
    }
    Archetype archetype = current.archetype();
    List<String> refused = new ArrayList<>();
    for (Iterator<String> names = body.fieldNames(); names.hasNext(); ) {
      String name = names.next();
      JsonNode value = body.get(name);
      if (archetype == Archetype.ISSUE
          && (name.equals(EntitySchemas.INSPIRED_BY)
              || name.equals(EntityWireProperties.PRIORITY))) {
        // An issue names no idea and takes no part in an order (qits-1819).
        refused.add(name + " is not a property of an issue");
      } else if (name.equals(EntitySchemas.INSPIRED_BY)) {
        // The idea the work was inspired by (qits-1387): no registry property, so judged here.
        EntitySchemas.inspiredByRefusal(value).ifPresent(refused::add);
      } else if (name.equals(EntityWireProperties.PRIORITY)) {
        // The ranking among siblings (qits-753): every archetype, no registry property.
        EntitySchemas.priorityRefusal(value).ifPresent(refused::add);
      } else if (name.equals(EntityWireProperties.TAGS)) {
        // The tags (qits-634): every archetype, every status, no registry property.
        EntitySchemas.tagsRefusal(value).ifPresent(refused::add);
      } else if (name.equals(EntityWireProperties.NEEDS)) {
        // The needs (qits-1903): the four kinds with a walk, every status, no registry property.
        if (!EntityWireProperties.hasNeeds(archetype)) {
          refused.add(EntitySchemas.needsNotPermitted(archetype));
        } else {
          refused.addAll(EntitySchemas.needsShapeRefusals(value));
          refused.addAll(needRefusals);
        }
      } else if (name.equals(EntityWireProperties.DEPENDS_ON)) {
        // The sibling edge is retired on every archetype (qits-1903, removed by qits-1908): needs
        // says what waits, and a body naming it is told so rather than "unknown property".
        refused.add(EntityWireProperties.DEPENDS_ON_RETIRED);
      } else if (name.equals(EntityWireProperties.ERROR_ISSUE)) {
        // The error issue a ticket was made from (qits-2538): a ticket's alone, no registry
        // property; null clears it.
        if (!EntityWireProperties.hasErrorIssue(archetype)) {
          refused.add(EntitySchemas.errorIssueNotPermitted(archetype));
        } else {
          EntitySchemas.errorIssueRefusal(value).ifPresent(refused::add);
        }
      } else if (MOVES.containsKey(name)) {
        String door = MOVES.get(name);
        refused.add(name + " is not written by a patch: it is " + door);
      } else if (SERVER_OWNED.contains(name)) {
        refused.add(name + " is server-owned and never written");
      } else if (!EDITABLE.containsKey(name)) {
        refused.add("unknown property: " + name);
      } else if (!Archetypes.spec(archetype).permits(EDITABLE.get(name))) {
        refused.add(
            new ArchetypeViolation(
                    archetype, EDITABLE.get(name), ArchetypeViolation.Reason.NOT_PERMITTED, null)
                .message());
      } else if (value.isNull()) {
        if (NOT_CLEARABLE.contains(name)) {
          refused.add(name + " cannot be cleared");
        }
      } else if (EDITABLE.get(name) == EntityProperty.ACCEPTANCE_CRITERIA) {
        EntitySchemas.listRefusal(name, value).ifPresent(refused::add);
      } else if (!value.isTextual()) {
        refused.add(name + " must be a string");
      } else if (name.equals("implementedAt") || name.equals("implementingAt")) {
        try {
          Instant.parse(value.textValue());
        } catch (DateTimeParseException e) {
          refused.add(name + " must be an ISO-8601 instant: " + value.textValue());
        }
      }
    }
    if (!refused.isEmpty()) {
      throw new BadRequestException(String.join("; ", refused));
    }

    String implementedAt = patchText(body, "implementedAt");
    String implementingAt = patchText(body, "implementingAt");
    return new EntityWrite(
        patchText(body, "title"),
        patchText(body, "description"),
        cleared(body, "description"),
        patchText(body, "impetus"),
        cleared(body, "impetus"),
        patchText(body, "ticketType"),
        patchText(body, "assignee"),
        cleared(body, "assignee"),
        patchText(body, "repositoryId"),
        implementedAt == null ? null : Instant.parse(implementedAt),
        cleared(body, "implementedAt"),
        implementingAt == null ? null : Instant.parse(implementingAt),
        criteria(body),
        patchText(body, EntitySchemas.INSPIRED_BY),
        cleared(body, EntitySchemas.INSPIRED_BY))
        .withPriority(priority(body), cleared(body, EntityWireProperties.PRIORITY))
        .withTags(EntitySchemas.tags(body.get(EntityWireProperties.TAGS)))
        .withRelatedTo(toId.apply(patchText(body, RELATED_TO)), cleared(body, RELATED_TO))
        .withErrorIssue(
            patchText(body, EntityWireProperties.ERROR_ISSUE),
            cleared(body, EntityWireProperties.ERROR_ISSUE));
  }

  /** The patch's priority (qits-753): null when absent or sent as null, else the integer. */
  private static Integer priority(JsonNode body) {
    JsonNode value = body.get(EntityWireProperties.PRIORITY);
    return value == null || value.isNull() ? null : value.intValue();
  }

  /**
   * The acceptance criteria as the patch states them (qits-887): null when the patch does not name
   * them (left alone), an empty list when it sends null (cleared), else the array's items.
   */
  private static List<String> criteria(JsonNode body) {
    JsonNode value = body.get("acceptanceCriteria");
    if (value == null) {
      return null;
    }
    return value.isNull() ? List.of() : EntitySchemas.strings(value).orElseThrow();
  }

  /** The property's value when it was sent as text; null when absent or sent as null. */
  private static String patchText(JsonNode body, String name) {
    JsonNode value = body.get(name);
    return value == null || value.isNull() ? null : value.textValue();
  }

  /** Whether the property was sent, and sent as null — RFC 7396's "remove". */
  private static boolean cleared(JsonNode body, String name) {
    JsonNode value = body.get(name);
    return value != null && value.isNull();
  }

  // --- the lifecycle move ----------------------------------------------------------------------

  /**
   * Moves {@code row} to {@code target}. The order is the doors': the epic's role (403), the binding
   * (403), the target (400), the move (409). The move goes through {@link EntityResolutions} — a
   * resolving move tears the row's refinement room down before the status lands — then the
   * archetype's hint, then {@link PhaseAdvance}, after the move is recorded and outside its
   * transaction: a transition that rolled back speaks to nobody, and a throw in the advance must not
   * touch a move that has already been answered for. {@code PhaseAdvance} returns at once for a
   * kind that runs no phase.
   */
  public TransitionedEntity move(SecurityIdentity identity, WorkEntity row, String target) {
    return move(identity, row, target, null, null);
  }

  /** {@link #move(SecurityIdentity, WorkEntity, String, WorkOutcome, String)} without a reason. */
  public TransitionedEntity move(
      SecurityIdentity identity,
      WorkEntity row,
      String target,
      WorkOutcome outcome,
      String supersededBy) {
    return move(identity, row, target, outcome, supersededBy, null);
  }

  /**
   * {@link #move(SecurityIdentity, WorkEntity, String)} stating why a drop closes the work
   * (qits-248): {@code supersededBy} may be a qualified id or a UUID, resolved here; one naming
   * nothing is handed on unchanged, for the move's own 400 about it. The rules are {@link
   * DropOutcome}'s, judged by the move.
   */
  public TransitionedEntity move(
      SecurityIdentity identity,
      WorkEntity row,
      String target,
      WorkOutcome outcome,
      String supersededBy,
      String reason) {
    Archetype archetype = row.archetype;
    if (reason != null && archetype != Archetype.ISSUE) {
      throw new BadRequestException("reason belongs to an issue's move; this is a " + archetype);
    }
    // qits:admin-agent is admitted too (qits-628 follow-up); remove it here if this door must
    // stay human-only. A bound agent is admitted too (qits-1174): it makes the claim the retired
    // transition_epic MCP tool made, with that tool's limits — its own project only (the binding
    // below), never SUPERSEDED, and recorded as a machine (EntityMovers never makes it a person).
    // A platform service (qits:system) is still refused an epic. The project's delivery desk
    // (qits:desk, qits-1596) moves an epic as the coordinator does, SUPERSEDED included, bound to
    // its own project by the requireProject below; so does a qits:desk-admin (epic qits-1621),
    // which is a desk and bound the same way.
    boolean epicByAgent =
        archetype == Archetype.EPIC
            && !identity.hasRole(AgentAccess.ADMIN_ROLE)
            && !identity.hasRole(AgentAccess.ADMIN_AGENT_ROLE)
            && !identity.hasRole(AgentAccess.DESK_ADMIN_ROLE)
            && !AgentAccess.isDesk(identity);
    if (epicByAgent && !EntitiesAgentAccess.bound(identity)) {
      throw new ForbiddenException(
          "Moving an epic's status is qits:admin's, or an agent's in its own project.");
    }
    EntitiesAgentAccess.requireProject(identity, row.projectId);
    if (epicByAgent && WorkEntityService.SUPERSEDE.equals(target)) {
      throw new ConflictException(
          "SUPERSEDED is an operation on a plan, not a status an agent claims — a person"
              + " supersedes an epic from the board.");
    }
    if (archetype == Archetype.ISSUE) {
      requireIssueMove(identity, target, reason);
    }
    if (archetype == Archetype.TICKET
        && EntityStatus.DONE.name().equals(target)
        && !EntityStatus.DONE.name().equals(row.status)
        && !(row.tags != null && row.tags.contains(WorkTag.CONDITION))) {
      // qits-150: the platform sets a ticket DONE when the wrapper release request carrying its
      // branch is finalized (TicketWrapperDone), and no caller of any role claims it instead —
      // qits:admin and qits:system included. DROPPED stays open to whoever may drop it. A ticket
      // already DONE is left to the lifecycle's own refusal, which says DONE is final. A condition
      // (WorkTag.CONDITION, qits-1972) is the one exception: it has no branch and no release, so
      // its DONE is claimed here and judged by the move's CONDITION_MET gate — a person or the
      // project's desk, nobody else. The bulk door keeps refusing it (refuseTicketDone).
      throw new ConflictException(
          "Ticket " + row.id + ": " + EntityTransitionService.TICKET_DONE_IS_THE_PLATFORMS + ".");
    }

    TransitionedEntity before = catalog.byIds(List.of(row.id)).get(row.id);
    // The mover's name is the audit's: a verified person's own, never a header (qits-887).
    // A project agent is stamped with its project's start_refined here, for PERSON_APPROVAL
    // (qits-2672).
    Mover mover = movers.ofMove(identity);
    DropOutcome drop = DropOutcome.of(outcome, entityId(blankToNull(supersededBy)));
    WorkEntityService.Transition moved =
        resolutions.transition(archetype, row.id, target, mover, drop);
    // A supersede spawns a second row in the same project, so one hint covers both.
    publisher.fire(moved.entity().projectId, ProjectChangeHint.Topic.of(archetype));
    if (reason != null && !reason.isBlank()) {
      addIssueReason(identity, moved.entity(), reason);
    }
    try {
      phaseAdvance.afterTransition(moved.entity(), moved.statusBefore(), mover.name());
    } catch (RuntimeException e) {
      // It says it must not throw; a throw is a bug in it and must not touch a recorded move.
      LOG.warnf(
          e,
          "Could not start the phase %s %s just moved into",
          archetype.name().toLowerCase(Locale.ROOT),
          moved.entity().id);
    }
    return qualifiedIds.qualify(
        TransitionedEntity.moved(moved.entity(), before, moved.statusBefore(), mover.name()));
  }

  /**
   * Who moves an issue (qits-1819), a 403 for anyone else: a person or the desk resolves it
   * (qits-1870), and so does a platform service (qits-2803: qits-deployments resolves the issue it
   * filed for a held deploy once the deploy goes ahead or is declined); a person or the desk makes
   * it OBSOLETE. The desk and a platform service give RESOLVED a one-line reason (a 400), as the
   * desk gives OBSOLETE, while a person's reason stays optional with RESOLVED. A word that is no
   * legal move is left to the move's own 409.
   */
  private void requireIssueMove(SecurityIdentity identity, String target, String reason) {
    boolean person = movers.of(identity).isPerson();
    if (EntityStatus.RESOLVED.name().equals(target)) {
      if (!person && !isDeskCaller(identity) && !isPlatformService(identity)) {
        throw new ForbiddenException(
            "Only the delivery desk, a platform service or a person resolves an issue.");
      }
      if (!person && (reason == null || reason.isBlank() || reason.lines().count() > 1)) {
        throw new BadRequestException("Moving an issue to RESOLVED needs a one-line reason.");
      }
    }
    if (EntityStatus.OBSOLETE.name().equals(target)) {
      if (!person && !isDeskCaller(identity)) {
        throw new ForbiddenException("Only the delivery desk or a person makes an issue obsolete.");
      }
      if (reason == null || reason.isBlank() || reason.lines().count() > 1) {
        throw new BadRequestException("Moving an issue to OBSOLETE needs a one-line reason.");
      }
    }
  }

  /** The move's reason, on the issue's thread. The move stands whatever happens here. */
  private void addIssueReason(SecurityIdentity identity, WorkEntity issue, String reason) {
    try {
      addComment(identity, issue, reason);
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not write the reason on issue %s", issue.id);
    }
  }

  /** The project's delivery desk, by either of its roles. */
  private static boolean isDeskCaller(SecurityIdentity identity) {
    return identity.hasRole(AgentAccess.DESK_ROLE) || identity.hasRole(AgentAccess.DESK_ADMIN_ROLE);
  }

  /**
   * A platform service client ({@code qits:system}, qits-2803), which files and resolves the issues
   * the platform raises by itself — qits-deployments' held deploy. It carries no {@code project}
   * claim, so {@link EntitiesAgentAccess} binds it to none, as on every door that admits it.
   */
  private static boolean isPlatformService(SecurityIdentity identity) {
    return identity.hasRole(AgentAccess.SYSTEM_ROLE);
  }

  // --- the block -------------------------------------------------------------------------------

  /**
   * Blocks or unblocks {@code entity}: the binding (403), then {@link EntityBlocks}' rules. The
   * remark on the thread is authored as the comment door authors it (qits-3423) — the bearer's agent
   * with its work item, else the principal — while the block's own {@code blockedBy} and the audit
   * row keep the principal.
   */
  public EntityBlocks.Blocked block(
      SecurityIdentity identity, WorkEntity entity, boolean blocked, String reason) {
    EntitiesAgentAccess.requireProject(identity, entity.projectId);
    String author = EntitiesPrincipal.commentAuthor(identity);
    String authorWorkId = callerAgents.workOf(identity).orElse(null);
    WorkEntity written =
        blocks.apply(
            entity, blocked, reason, author, authorWorkId, EntitiesPrincipal.changedBy(identity));
    publisher.fire(written.projectId, ProjectChangeHint.Topic.of(written.archetype));
    return EntityBlocks.Blocked.of(written);
  }

  // --- the thread ------------------------------------------------------------------------------

  /**
   * The entity's thread, oldest first, as {@code identity} reads it: each comment's {@code
   * authorAgentOf} resolved for the whole thread in one pass, and {@code editable} for this caller.
   */
  public List<CommentDto> comments(SecurityIdentity identity, WorkEntity entity) {
    List<EntityComment> thread = comments.listComments(entity.id);
    Map<String, String> agentsOf = qualifiedIdsOf(thread);
    return thread.stream()
        .map(c -> toDto(identity, c, c.authorWorkId == null ? null : agentsOf.get(c.authorWorkId)))
        .toList();
  }

  /**
   * A remark on the entity's thread, its author stamped from the caller: the bearer's agent when
   * it carries one (qits-1448), with that agent's work item resolved here — before the write, so the
   * write stays one short transaction — otherwise the principal.
   */
  public CommentDto addComment(SecurityIdentity identity, WorkEntity entity, String body) {
    EntitiesAgentAccess.requireProject(identity, entity.projectId);
    String author = EntitiesPrincipal.commentAuthor(identity);
    String authorWorkId = callerAgents.workOf(identity).orElse(null);
    EntityComment comment =
        comments.addComment(
            entity.id, body, author, authorWorkId, EntitiesPrincipal.changedBy(identity));
    publisher.fire(entity.projectId, ProjectChangeHint.Topic.of(entity.archetype));
    CommentDto written = toDto(identity, comment);
    String root = rootOf(entity);
    try {
      tellTheAgent(identity, entity, root, written, authorWorkId);
    } catch (RuntimeException e) {
      // The comment is written; nothing about telling anybody may turn that into a failure.
      LOG.warnf(e, "Could not tell anybody about comment %s", comment.id);
    }
    try {
      commented.onCommented(
          entity,
          root,
          written,
          CallerDisplayName.of(identity),
          EntitiesPrincipal.changedBy(identity));
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not announce comment %s", comment.id);
    }
    return written;
  }

  /**
   * The comment's root work item, for the turn and the event (qits-2518), or null when it could not
   * be read: the comment is written, so nothing here may turn that into a failure.
   */
  private String rootOf(WorkEntity entity) {
    try {
      return entities.auditRootOf(entity);
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not read the root work item of %s", entity.id);
      return null;
    }
  }

  /**
   * The notification (qits-1448): the comment is committed by now, and the agent of the entity's
   * root work item — agents are keyed by root (qits-1152), so a task's comment reaches its epic's
   * agent — is handed one turn naming who commented and on what. An agent's comment on its own
   * root item, and one whose agent could not be resolved, tell nobody: a turn to oneself would make
   * the agent comment, which would turn it again, so the rule fails closed.
   */
  private void tellTheAgent(
      SecurityIdentity identity,
      WorkEntity entity,
      String target,
      CommentDto written,
      String authorWorkId) {
    if (target == null) {
      return;
    }
    if (EntitiesPrincipal.agentOf(identity).isPresent()
        && (authorWorkId == null || authorWorkId.equals(target))) {
      return;
    }
    String who =
        written.authorAgentOf() != null
            ? CallerAgents.agentName(written.authorAgentOf())
            : CallerDisplayName.of(identity);
    String commentedOn = read(entity).qualifiedId();
    if (commentedOn == null) {
      commentedOn = entity.id;
    }
    commentTurns.tell(target, commentedOn, CommentTurns.text(who, commentedOn));
  }

  /** The comment {@code commentId}, or a 404. */
  public EntityComment comment(String commentId) {
    return comments.getComment(commentId);
  }

  /**
   * The comment {@code commentId} on {@code entity}'s thread: a comment on another entity's thread
   * is a 404 here, the same answer as one that does not exist, because the path named the pair.
   */
  public EntityComment comment(WorkEntity entity, String commentId) {
    EntityComment comment = comments.getComment(commentId);
    if (!entity.id.equals(comment.entityId)) {
      throw new NotFoundException("Comment not found on this entity: " + commentId);
    }
    return comment;
  }

  /** The entity a comment hangs on — any archetype — for its project and its topic. */
  public WorkEntity entityOf(EntityComment comment) {
    return entities.find(comment.entityId);
  }

  /**
   * Edits a comment's text by merge patch: the binding (403), the authorship (403), the patch
   * (400), the write. {@code entity} is the comment's own. Only the comment's author may edit it
   * (qits-1448) — an admin included: one who disagrees writes a new comment or deletes.
   */
  public CommentDto editComment(
      SecurityIdentity identity, WorkEntity entity, EntityComment comment, JsonNode patch) {
    EntitiesAgentAccess.requireProject(identity, entity.projectId);
    if (!isAuthor(identity, comment)) {
      throw new ForbiddenException("Only the comment's author may edit it.");
    }
    String body = commentBodyOf(patch);
    EntityComment edited =
        comments.updateComment(comment.id, body, EntitiesPrincipal.changedBy(identity));
    publisher.fire(entity.projectId, ProjectChangeHint.Topic.of(entity.archetype));
    return toDto(identity, edited);
  }

  /**
   * Whether {@code identity} wrote {@code comment}. A caller is exactly one comment author: with an
   * {@code agent} claim that is a uuid it is that agent, and owns only the comments whose author is
   * that agent id; without one it is its principal, and owns only the comments whose author is that
   * principal's name. A comment with no author is nobody's.
   *
   * <p>The legacy arm — an agent editing what it wrote under its token subject before qits-1448 —
   * is gone since qits-3423: it let every agent token of one principal edit whatever that
   * principal had authored.
   */
  static boolean isAuthor(SecurityIdentity identity, EntityComment comment) {
    return comment.author != null
        && comment.author.equals(EntitiesPrincipal.commentAuthor(identity));
  }

  /** One comment as {@code identity} reads it, its agent's work item resolved on its own. */
  private CommentDto toDto(SecurityIdentity identity, EntityComment comment) {
    String agentOf =
        comment.authorWorkId == null
            ? null
            : qualifiedIdsOf(List.of(comment)).get(comment.authorWorkId);
    return toDto(identity, comment, agentOf);
  }

  private CommentDto toDto(SecurityIdentity identity, EntityComment comment, String authorAgentOf) {
    CommentDto row = commentMapper.toDto(comment);
    return new CommentDto(
        row.id(),
        row.entityId(),
        row.author(),
        authorAgentOf,
        row.body(),
        row.createdAt(),
        row.updatedAt(),
        isAuthor(identity, comment));
  }

  /**
   * The qualified id of every distinct {@code authorWorkId} in {@code thread}: one entity read and
   * one slug read for the lot ({@link QualifiedEntityIds}). A work item that is gone, or whose
   * project is, is simply absent from the answer.
   */
  private Map<String, String> qualifiedIdsOf(List<EntityComment> thread) {
    Set<String> workIds = new LinkedHashSet<>();
    for (EntityComment c : thread) {
      if (c.authorWorkId != null) {
        workIds.add(c.authorWorkId);
      }
    }
    if (workIds.isEmpty()) {
      return Map.of();
    }
    Map<String, String> qualified = new HashMap<>();
    qualifiedIds
        .qualifyEntities(catalog.byIds(workIds))
        .forEach(
            (id, row) -> {
              if (row.qualifiedId() != null) {
                qualified.put(id, row.qualifiedId());
              }
            });
    return qualified;
  }

  /** Deletes a comment; {@code entity} is the comment's own, resolved before the delete. */
  public void deleteComment(SecurityIdentity identity, WorkEntity entity, EntityComment comment) {
    // The delivery desk (qits-1596) deletes as the coordinator does, in its own project only.
    EntitiesAgentAccess.requireProject(identity, entity.projectId);
    comments.deleteComment(comment.id, EntitiesPrincipal.changedBy(identity));
    publisher.fire(entity.projectId, ProjectChangeHint.Topic.of(entity.archetype));
  }

  /** The new text, or one 400 carrying every complaint about the patch. */
  private static String commentBodyOf(JsonNode patch) {
    if (patch == null || !patch.isObject()) {
      throw new BadRequestException("a merge patch must be a JSON object");
    }
    if (patch.isEmpty()) {
      throw new BadRequestException("a merge patch must name at least one property");
    }
    List<String> refused = new ArrayList<>();
    for (Iterator<String> names = patch.fieldNames(); names.hasNext(); ) {
      String name = names.next();
      JsonNode value = patch.get(name);
      if (name.equals("body")) {
        if (value.isNull()) {
          refused.add("body cannot be cleared — delete the comment instead");
        } else if (!value.isTextual()) {
          refused.add("body must be a string");
        } else if (value.textValue().isBlank()) {
          refused.add("body must not be blank");
        }
      } else if (COMMENT_SERVER_OWNED.contains(name)) {
        refused.add(name + " is server-owned and never written");
      } else {
        refused.add("unknown property: " + name);
      }
    }
    if (!refused.isEmpty()) {
      throw new BadRequestException(String.join("; ", refused));
    }
    return patch.get("body").textValue();
  }

  // --- the transition --------------------------------------------------------------------------

  /**
   * Applies a stated post-state and answers what was written, keyed the way the request was. Every
   * id in the request may be a qualified id ({@link #toIds}); the answer
   * is keyed by the keys exactly as they were sent, so a caller reads its statement and the result
   * side by side whichever form it used.
   */
  public Map<String, TransitionedEntity> transition(
      SecurityIdentity identity, Map<String, EntityTransition> request) {
    Map<String, String> keys = new LinkedHashMap<>();
    Map<String, EntityTransition> stated = request;
    if (request != null) {
      stated = toIds(request, keys);
    }
    requireAgentProjects(identity, stated);
    requireCreateAndPatchRules(identity, stated);
    Map<String, TransitionedEntity> written =
        transitions.transition(stated, EntitiesPrincipal.changedBy(identity));
    // A resolved entity's room goes as the status move's does (qits-3441), here after the commit.
    resolutions.afterWrite(written.values());

    Set<String> projects = new LinkedHashSet<>();
    for (TransitionedEntity entity : written.values()) {
      projects.add(entity.projectId());
    }
    for (String projectId : projects) {
      epicHints.fire(projectId);
      ticketHints.fire(projectId);
    }
    // One slug lookup for the whole batch, and the map keeps its keys. The service leaves
    // qualifiedId null because epics cannot see domain; this is where it is filled.
    Map<String, TransitionedEntity> answer = qualifiedIds.qualifyEntities(written);
    if (keys.isEmpty()) {
      return answer;
    }
    Map<String, TransitionedEntity> asSent = new LinkedHashMap<>();
    answer.forEach((id, entity) -> asSent.put(keys.getOrDefault(id, id), entity));
    return asSent;
  }

  /**
   * One entity's whole post-state, stated at its own address — {@code PUT /work/{qualifiedId}}: the
   * transition of a one-entry map, keyed by the row's UUID.
   */
  public TransitionedEntity put(
      SecurityIdentity identity, WorkEntity row, EntityTransition state) {
    // The row's own project first, in the doors' refusal order; the batch binding below adds the
    // parent the state names.
    EntitiesAgentAccess.requireProject(identity, row.projectId);
    if (state == null) {
      throw new BadRequestException("a PUT must state the entity: a JSON object");
    }
    Map<String, EntityTransition> request = new LinkedHashMap<>();
    request.put(row.id, state);
    return transition(identity, request).get(row.id);
  }

  /**
   * <b>A transition body read entry by entry</b>: each entry an {@link EntityTransition}, once the
   * retired sibling edge is refused by name (qits-1903). {@code EntityTransition} has no slot for
   * {@link EntityWireProperties#DEPENDS_ON} any more (qits-1908), and Jackson drops a property it
   * has no slot for, so the refusal is asked of the body before it is read. Every entry naming it is
   * one clause of the one 400; an entry that is not an entity at all is the 400 Jackson's own
   * reading answers.
   */
  public Map<String, EntityTransition> entries(Map<String, JsonNode> body) {
    if (body == null) {
      return null;
    }
    Map<String, EntityTransition> entries = new LinkedHashMap<>();
    List<String> refused = new ArrayList<>();
    for (Map.Entry<String, JsonNode> entry : body.entrySet()) {
      JsonNode value = entry.getValue();
      if (value != null && value.isObject() && value.hasNonNull(EntityWireProperties.DEPENDS_ON)) {
        refused.add(entry.getKey() + ": " + EntityWireProperties.DEPENDS_ON_RETIRED);
        continue;
      }
      entries.put(entry.getKey(), entry(value));
    }
    if (!refused.isEmpty()) {
      throw new BadRequestException(String.join("; ", refused));
    }
    return entries;
  }

  /** One entry of {@link #entries}, or the whole state of a {@code PUT}: null for a JSON null. */
  public EntityTransition entry(JsonNode value) {
    if (value == null || value.isNull()) {
      return null;
    }
    if (value.isObject() && value.hasNonNull(EntityWireProperties.DEPENDS_ON)) {
      throw new BadRequestException(EntityWireProperties.DEPENDS_ON_RETIRED);
    }
    try {
      return json.treeToValue(value, EntityTransition.class);
    } catch (JsonProcessingException e) {
      throw new BadRequestException(
          "a transition entry is the entity in full: " + e.getOriginalMessage());
    }
  }

  /**
   * The request with every entity id resolved to the UUID the transition compares: the keys, and
   * each entry's {@code parent} and {@code supersededBy}. A value that resolves
   * to nothing is handed on unchanged, for the transition's own 400 about an id naming nothing —
   * the contract the transition door has always kept. {@code keys} is filled with UUID → the key as
   * sent, for the answer.
   */
  private Map<String, EntityTransition> toIds(
      Map<String, EntityTransition> request, Map<String, String> keys) {
    Map<String, String> resolved = new HashMap<>();
    Map<String, EntityTransition> out = new LinkedHashMap<>();
    List<String> refused = new ArrayList<>();
    for (Map.Entry<String, EntityTransition> entry : request.entrySet()) {
      String id = resolveOrKeep(entry.getKey(), resolved);
      String earlier = keys.putIfAbsent(id, entry.getKey());
      if (earlier != null) {
        refused.add(earlier + " and " + entry.getKey() + " name the same entity");
        continue;
      }
      out.put(id, withIds(entry.getValue(), resolved));
    }
    if (!refused.isEmpty()) {
      throw new BadRequestException(String.join("; ", refused));
    }
    return out;
  }

  private EntityTransition withIds(EntityTransition entry, Map<String, String> resolved) {
    if (entry == null) {
      return null;
    }
    EntityTransition.Membership membership = entry.membership();
    if (membership != null && membership.parent() != null) {
      membership =
          new EntityTransition.Membership(
              resolveOrKeep(membership.parent(), resolved), membership.position());
    }
    return new EntityTransition(
        entry.archetype(),
        membership,
        entry.title(),
        entry.description(),
        entry.status(),
        entry.ticketType(),
        entry.impetus(),
        entry.assignee(),
        resolveOrKeep(entry.supersededBy(), resolved),
        entry.repositoryId(),
        entry.implementedAt(),
        entry.acceptanceCriteria(),
        entry.outcome());
  }

  private String resolveOrKeep(String named, Map<String, String> resolved) {
    if (named == null || named.isBlank()) {
      return named;
    }
    return resolved.computeIfAbsent(named, this::entityId);
  }

  /**
   * An entity named either way, as the UUID a writer compares: a qualified id resolved, and a value
   * naming nothing handed on unchanged, for the writer's own refusal about it.
   */
  private String entityId(String named) {
    if (named == null) {
      return null;
    }
    try {
      return ids.resolve(named).id;
    } catch (NotFoundException unknown) {
      return named;
    }
  }

  /**
   * <b>A PUT and a transition write the assignee and the repository by the rules create and PATCH
   * apply</b> (qits-3422), in PATCH's order: the holder's 409 for every entry first, then each
   * repository's 404 or 400 — before the transition judges the rest of the body or writes anything.
   *
   * <p>Both doors restate the whole row on every save, so only a value that <b>changes</b> is a
   * write here: the assignee the row holds, restated, takes nothing (the claim rule of {@code
   * AssigneeWrites.claim}), and the repository the row already names, restated, is not asked again
   * — an edit of a task's title must not fail on a repository that has since left the project. An
   * absent or blank value clears, and clearing another holder's assignee is taking the item too. A
   * repository is judged only where the stated archetype has one; elsewhere it is the transition's
   * own 400. An entry whose id names no row is left to the transition's own 400.
   */
  private void requireCreateAndPatchRules(
      SecurityIdentity identity, Map<String, EntityTransition> stated) {
    if (stated == null || stated.isEmpty()) {
      return;
    }
    Map<String, TransitionedEntity> current = catalog.byIds(stated.keySet());
    for (Map.Entry<String, EntityTransition> entry : stated.entrySet()) {
      TransitionedEntity row = current.get(entry.getKey());
      if (row != null
          && entry.getValue() != null
          && !Objects.equals(
              asWritten(entry.getValue().assignee()), asWritten(row.assignee()))) {
        refuseAnotherHoldersItem(identity, row);
      }
    }
    for (Map.Entry<String, EntityTransition> entry : stated.entrySet()) {
      TransitionedEntity row = current.get(entry.getKey());
      EntityTransition target = entry.getValue();
      if (row == null
          || target == null
          || target.archetype() == null
          || !Archetypes.spec(target.archetype()).permits(EntityProperty.REPOSITORY_ID)) {
        // An archetype with no repository is the transition's own 400.
        continue;
      }
      String repositoryId = asWritten(target.repositoryId());
      if (repositoryId != null && !repositoryId.equals(row.repositoryId())) {
        requireRepositoryIn(repositoryId, row.projectId());
      }
    }
  }

  /** A stated value as the transition writes it: blank is null, anything else untouched. */
  private static String asWritten(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  /**
   * Refuses a bound agent the whole batch unless every project it touches is the token's.
   *
   * <p>The parents are collected as well as the keys because a membership edge is where a batch
   * reaches out of itself: an entry may hang a row it does own under a parent in somebody else's
   * project, which is a write to that project's tree whatever the map's keys say.
   */
  private void requireAgentProjects(
      SecurityIdentity identity, Map<String, EntityTransition> request) {
    if (request == null || request.isEmpty() || !EntitiesAgentAccess.bound(identity)) {
      return;
    }
    Set<String> named = new LinkedHashSet<>(request.keySet());
    for (EntityTransition entry : request.values()) {
      if (entry != null && entry.parent() != null) {
        named.add(entry.parent());
      }
    }
    for (TransitionedEntity resolved : catalog.byIds(named).values()) {
      EntitiesAgentAccess.requireProject(identity, resolved.projectId());
    }
  }

  // --- the delete ------------------------------------------------------------------------------

  /**
   * Deletes {@code row} and its subtree (qits-970), by the rules the per-archetype deletes kept: a
   * root's delete — an epic's, a ticket's — is {@code qits:admin} alone, as the deleted {@code DELETE
   * /epics/{id}} and {@code DELETE /tickets/{id}} were (deleting is on no agent's surface: an agent
   * that could delete what it disagrees with could erase the record of its own mistake); a feature's
   * and a task's admit the agent bound to its project. The project is read before the write — afterwards there is no row to read it from.
   */
  public void delete(SecurityIdentity identity, WorkEntity row) {
    Archetype archetype = row.archetype;
    if (archetype == Archetype.ISSUE) {
      throw new ConflictException(
          "An issue is not deleted: move it to OBSOLETE through POST"
              + " /projects/api/work/{qualifiedId}/status.");
    }
    // qits:admin-agent is admitted too (qits-628 follow-up); remove it here if this door must
    // stay human-only. So is the project's delivery desk (qits-1596) and its qits:desk-admin (epic
    // qits-1621), bound to its own project by the requireProject below.
    if ((archetype == Archetype.EPIC || archetype == Archetype.TICKET)
        && !identity.hasRole(AgentAccess.ADMIN_ROLE)
        && !identity.hasRole(AgentAccess.ADMIN_AGENT_ROLE)
        && !identity.hasRole(AgentAccess.DESK_ADMIN_ROLE)
        && !AgentAccess.isDesk(identity)) {
      throw new ForbiddenException(
          "Deleting "
              + (archetype == Archetype.EPIC ? "an epic" : "a ticket")
              + " is qits:admin alone: deleting is on no agent's surface.");
    }
    EntitiesAgentAccess.requireProject(identity, row.projectId);
    // After every refusal, before the row goes: a deleted entity's room is unreachable (qits-3219).
    resolutions.beforeDelete(archetype, row.id);
    entities.delete(archetype, row.id, EntitiesPrincipal.changedBy(identity));
    publisher.fire(row.projectId, ProjectChangeHint.Topic.of(archetype));
  }

  // --- the children ----------------------------------------------------------------------------

  /** The archetype whose rows hang under {@code parent}: an epic's features, a feature's tasks. */
  private static Archetype childKindOf(Archetype parent) {
    for (Archetype candidate : Archetype.values()) {
      if (WorkEntityService.parentKindOf(candidate) == parent) {
        return candidate;
      }
    }
    return null;
  }

  /**
   * The direct children of {@code parent} in membership order, in the merged shape and qualified —
   * an epic's features, a feature's tasks (qits-970). A kind nothing hangs under has none: the empty
   * list is the true answer, not a refusal.
   */
  public List<TransitionedEntity> children(WorkEntity parent) {
    Archetype kind = childKindOf(parent.archetype);
    if (kind == null) {
      return List.of();
    }
    List<String> childIds =
        entities.listChildren(kind, parent.id).stream().map(child -> child.entity().id).toList();
    Map<String, TransitionedEntity> found = catalog.byIds(childIds);
    // What each child needs (qits-1903): two queries for the page, never one per child.
    Map<String, List<NeedRef>> needs = workNeeds.ofEntities(childIds);
    return qualifiedIds.qualifyEntities(
        childIds.stream()
            .map(found::get)
            .filter(Objects::nonNull)
            .map(
                child -> child.withNeeds(needs.getOrDefault(child.id(), List.of())))
            .toList());
  }

  /**
   * A new child of {@code parent}: the create of its child kind with the parent the path names
   * (qits-970). The body is the child archetype's create schema minus {@code archetype}, {@code
   * parent} and {@code project}, which the path decides — so every rule is {@link #create}'s, and a
   * need takes a qualified id there too. A kind nothing hangs under is a 409.
   */
  public TransitionedEntity createChild(SecurityIdentity identity, WorkEntity parent, JsonNode body) {
    Archetype kind = childKindOf(parent.archetype);
    if (kind == null) {
      throw new ConflictException(
          "A "
              + WorkEntityService.nounOf(parent.archetype).toLowerCase(Locale.ROOT)
              + " has no children: only an epic (its features) and a feature (its tasks) do.");
    }
    if (body == null || !body.isObject()) {
      throw new BadRequestException("a child must be a JSON object");
    }
    List<String> named = new ArrayList<>();
    for (String decided : List.of("archetype", EntitySchemas.PARENT, EntitySchemas.PROJECT)) {
      if (body.has(decided)) {
        named.add(decided);
      }
    }
    if (!named.isEmpty()) {
      throw new BadRequestException(
          String.join(", ", named)
              + (named.size() == 1 ? " is" : " are")
              + " decided by the path: the parent is the entity it names, and the child's"
              + " archetype is "
              + kind);
    }
    com.fasterxml.jackson.databind.node.ObjectNode create =
        com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
    create.put("archetype", kind.name());
    create.put(EntitySchemas.PARENT, parent.id);
    create.setAll((com.fasterxml.jackson.databind.node.ObjectNode) body);
    return create(identity, create);
  }

  // --- the history -----------------------------------------------------------------------------

  /**
   * The change history behind {@code named}, newest first (qits-970). A root — an epic, a ticket, an
   * issue — answers its whole subtree, every row stamped with its id as the subtree key (an epic's
   * features, tasks and every thread under it), which is what {@code GET /epics/{id}/audit} answers;
   * a feature or a task answers its own rows. The log outlives the rows, so a UUID that names no
   * entity any more is still read as a subtree key, exactly as the epic route reads it; a qualified
   * id naming nothing is the resolver's 404, since nothing is left to resolve it through. A UUID
   * is read as the subtree key whether or not it also happens to match the qualified-id grammar
   * (a last group of all digits does both); anything else that parses as a qualified id still
   * rethrows the 404.
   */
  public List<AuditEntryDto> audit(String named) {
    WorkEntity row;
    try {
      row = ids.resolve(named);
    } catch (NotFoundException unknown) {
      if (named == null || named.isBlank()) {
        throw unknown;
      }
      String trimmed = named.trim();
      if (!eu.wohlben.qits.projects.entitieshost.CommitSubjectEntities.isUuid(trimmed)
          && eu.wohlben.qits.projects.entitieshost.CommitSubjectEntities.parse(trimmed)
              .isPresent()) {
        throw unknown;
      }
      return auditEntries(audits.listForEpic(trimmed));
    }
    if (Archetypes.mayBeRoot(row.archetype)) {
      return auditEntries(audits.listForEpic(row.id));
    }
    return auditEntries(
        audits.listForEntity(AuditEntityType.valueOf(row.archetype.name()), row.id));
  }

  private List<AuditEntryDto> auditEntries(List<AuditEntry> entries) {
    return entries.stream().map(auditMapper::toDto).toList();
  }

  // --- the project's listing -------------------------------------------------------------------

  /**
   * A project's entities, in tree order, optionally narrowed to one archetype, one status and the
   * direct children of one parent (UUID or qualified id). The project is its id or its slug.
   */
  public List<EntitySummary> list(
      String projectIdOrSlug, String archetype, String status, String parent) {
    return list(projectIdOrSlug, archetype, status, parent, null, null);
  }

  /**
   * {@link #list(String, String, String, String)}, also narrowed to one drop outcome (qits-248, a
   * 400 for a word naming none) and to the items naming one entity as their {@code supersededBy} —
   * the reverse link, what that entity closed. The entity is a qualified id or a UUID; one naming
   * nothing is the resolver's 404, as the parent's is.
   */
  public List<EntitySummary> list(
      String projectIdOrSlug,
      String archetype,
      String status,
      String parent,
      String outcome,
      String supersededBy) {
    return list(projectIdOrSlug, archetype, status, parent, outcome, supersededBy, null);
  }

  /**
   * {@link #list(String, String, String, String, String, String)}, also narrowed to the items
   * carrying one tag (qits-634) — its name or its kebab form ({@code reserved-for-human}), any case;
   * a 400 for a word naming none.
   */
  public List<EntitySummary> list(
      String projectIdOrSlug,
      String archetype,
      String status,
      String parent,
      String outcome,
      String supersededBy,
      String tag) {
    return list(
        projectIdOrSlug, archetype, status, parent, outcome, supersededBy, tag, null, null, null,
        null, null);
  }

  /** The most rows one work list answers under {@code limit} (qits-2595); more is a 400. */
  public static final int MAX_LIST_LIMIT = 200;

  /** The statuses {@code active=true} leaves out (qits-2595): finished work. */
  private static final Set<String> FINISHED =
      Set.of(EntityStatus.VERIFIED.name(), EntityStatus.DONE.name(), EntityStatus.DROPPED.name());

  /**
   * {@link #list(String, String, String, String, String, String, String)}, also narrowed for a
   * long-running agent (qits-2595): to one {@code assignee} (an exact match, both sides trimmed; a
   * blank one is a 400), to {@code unassigned=true} — work it may take ({@link Takeable}), read
   * after the needs are attached because it reads {@code unmetNeeds} — and to {@code active=true}
   * (neither VERIFIED, DONE nor DROPPED). {@code order=priority} sorts in the {@link BacklogOrder}
   * instead of tree order, and {@code limit} (1..{@value #MAX_LIST_LIMIT}) keeps the first rows
   * after filtering and ordering. A flag naming anything but {@code true}, another order, a limit
   * out of range, and an assignee together with {@code unassigned=true} are each a 400.
   */
  public List<EntitySummary> list(
      String projectIdOrSlug,
      String archetype,
      String status,
      String parent,
      String outcome,
      String supersededBy,
      String tag,
      String assignee,
      String unassigned,
      String active,
      String order,
      String limit) {
    return list(
        projectIdOrSlug, archetype, status, parent, outcome, supersededBy, tag, assignee,
        unassigned, active, order, limit, null);
  }

  /**
   * {@link #list(String, String, String, String, String, String, String, String, String, String,
   * String, String)}, also narrowed to the tickets made from one error issue (qits-2538): {@code
   * errorIssue} is an exact match on the fingerprint, ANDed with the rest; one that is no
   * fingerprint is a 400.
   */
  public List<EntitySummary> list(
      String projectIdOrSlug,
      String archetype,
      String status,
      String parent,
      String outcome,
      String supersededBy,
      String tag,
      String assignee,
      String unassigned,
      String active,
      String order,
      String limit,
      String errorIssue) {
    if (errorIssue != null && !EntityWireProperties.isErrorIssue(errorIssue)) {
      throw new BadRequestException(EntityWireProperties.errorIssueMalformed(errorIssue));
    }
    String holder = null;
    if (assignee != null) {
      holder = assignee.trim();
      if (holder.isEmpty()) {
        throw new BadRequestException("assignee must not be blank");
      }
    }
    boolean takeable = listFlag("unassigned", unassigned);
    if (holder != null && takeable) {
      throw new BadRequestException("assignee and unassigned exclude each other");
    }
    boolean activeOnly = listFlag("active", active);
    if (order != null && !"priority".equals(order)) {
      throw new BadRequestException("order must be priority");
    }
    Integer rows = listLimit(limit);
    List<EntitySummary> listed =
        filtered(projectIdOrSlug, archetype, status, parent, outcome, supersededBy, tag, errorIssue);
    String named = holder;
    java.util.stream.Stream<EntitySummary> narrowed =
        listed.stream()
            .filter(e -> named == null || (e.assignee() != null && named.equals(e.assignee().trim())))
            .filter(e -> !takeable || Takeable.test(e))
            .filter(e -> !activeOnly || !FINISHED.contains(e.status()));
    if (order != null) {
      narrowed = narrowed.sorted(BacklogOrder.ORDER);
    }
    if (rows != null) {
      narrowed = narrowed.limit(rows);
    }
    return narrowed.toList();
  }

  /** A listing flag (qits-2595): absent is false, {@code true} is true, anything else a 400. */
  private static boolean listFlag(String name, String value) {
    if (value == null) {
      return false;
    }
    if ("true".equals(value)) {
      return true;
    }
    throw new BadRequestException(name + " must be true");
  }

  /** {@code limit} (qits-2595): absent is null, else an integer 1..{@value #MAX_LIST_LIMIT}. */
  private static Integer listLimit(String value) {
    if (value == null) {
      return null;
    }
    String message = "limit must be an integer from 1 to " + MAX_LIST_LIMIT;
    int parsed;
    try {
      parsed = Integer.parseInt(value.trim());
    } catch (NumberFormatException notANumber) {
      throw new BadRequestException(message);
    }
    if (parsed < 1 || parsed > MAX_LIST_LIMIT) {
      throw new BadRequestException(message);
    }
    return parsed;
  }

  /** The listing narrowed by the first eight filters, in tree order, needs attached. */
  private List<EntitySummary> filtered(
      String projectIdOrSlug,
      String archetype,
      String status,
      String parent,
      String outcome,
      String supersededBy,
      String tag,
      String errorIssue) {
    WorkTag tagged = blank(tag) ? null : listTag(tag);
    Archetype kind = blank(archetype) ? null : listArchetype(archetype);
    String word = blank(status) ? null : listStatus(status);
    if (kind != null && word != null && !Archetypes.legalStatuses(kind).contains(word)) {
      throw new BadRequestException("Unknown status: " + status);
    }
    WorkOutcome closedAs = blank(outcome) ? null : listOutcome(outcome);
    String project = ids.resolveProject(projectIdOrSlug).id;
    String parentId = blank(parent) ? null : ids.resolve(parent).id;
    String successorId = blank(supersededBy) ? null : ids.resolve(supersededBy).id;
    List<TransitionedEntity> found =
        catalog.listByProjectWithoutDescription(project).stream()
            .filter(entity -> kind == null || entity.archetype() == kind)
            .filter(entity -> word == null || word.equals(entity.status()))
            .filter(entity -> parentId == null || parentId.equals(entity.parent()))
            .filter(entity -> closedAs == null || closedAs == entity.outcome())
            .filter(entity -> successorId == null || successorId.equals(entity.supersededBy()))
            .filter(entity -> tagged == null || entity.tags().contains(tagged))
            .filter(entity -> errorIssue == null || errorIssue.equals(entity.errorIssue()))
            .toList();
    // What each entry needs (qits-1903): two queries for the whole project, never one per entry.
    Map<String, List<NeedRef>> needs = found.isEmpty() ? Map.of() : workNeeds.ofProject(project);
    return qualifiedIds
        .qualifyEntities(
            found.stream()
                .map(
                    entity -> entity.withNeeds(needs.getOrDefault(entity.id(), List.of())))
                .toList())
        .stream()
        .map(EntitySummary::of)
        .toList();
  }

  /** The most distinct ids one briefs read takes (qits-1897); more is a 400. */
  public static final int MAX_BRIEF_IDS = 200;

  /**
   * <b>The named work items of a project, in brief</b> (qits-1897): each value a qualified id, or
   * several comma-separated. An id that names nothing in the project — unknown, another project's,
   * malformed — is left out rather than refused, duplicates collapse, and the answer keeps the
   * order the ids were first named. One query for all of them. The project is its id or its slug
   * (a 404 for neither); more than {@link #MAX_BRIEF_IDS} distinct ids is a 400.
   */
  public WorkBriefs briefs(String projectIdOrSlug, List<String> requested) {
    Set<String> named = new LinkedHashSet<>();
    for (String value : requested == null ? List.<String>of() : requested) {
      if (value == null) {
        continue;
      }
      for (String part : value.split(",")) {
        String trimmed = part.trim();
        if (!trimmed.isEmpty()) {
          named.add(trimmed.toLowerCase(Locale.ROOT));
        }
      }
    }
    if (named.size() > MAX_BRIEF_IDS) {
      throw new BadRequestException(
          "Too many ids: " + named.size() + " — at most " + MAX_BRIEF_IDS + " per request");
    }
    eu.wohlben.qits.projects.entity.Project project = ids.resolveProject(projectIdOrSlug);
    Set<Long> numbers = new LinkedHashSet<>();
    for (String id : named) {
      eu.wohlben.qits.projects.entitieshost.CommitSubjectEntities.parse(id)
          .filter(q -> q.projectSlug().equalsIgnoreCase(project.slug))
          .ifPresent(q -> numbers.add(q.number()));
    }
    Map<Long, eu.wohlben.qits.entities.persistence.WorkEntityRepository.Brief> found =
        new HashMap<>();
    catalog.briefs(project.id, numbers).forEach(row -> found.put(row.number(), row));
    List<WorkBriefs.WorkBrief> briefs = new ArrayList<>();
    for (Long number : numbers) {
      var row = found.get(number);
      if (row != null) {
        briefs.add(
            new WorkBriefs.WorkBrief(
                row.id(),
                QualifiedEntityIds.render(project.slug, row.number()),
                row.archetype(),
                row.status(),
                row.title(),
                row.updatedAt()));
      }
    }
    return new WorkBriefs(List.copyOf(briefs));
  }

  private static Archetype listArchetype(String word) {
    try {
      return Archetype.valueOf(word.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new BadRequestException("Unknown archetype: " + word);
    }
  }

  private static String listStatus(String word) {
    try {
      return EntityStatus.valueOf(word.trim().toUpperCase(Locale.ROOT)).name();
    } catch (IllegalArgumentException e) {
      throw new BadRequestException("Unknown status: " + word);
    }
  }

  private static WorkOutcome listOutcome(String word) {
    return WorkOutcome.parse(word)
        .orElseThrow(
            () ->
                new BadRequestException(
                    "Unknown outcome: "
                        + word
                        + " — one of "
                        + String.join(", ", WorkOutcome.words())));
  }

  private static WorkTag listTag(String word) {
    return WorkTag.parse(word)
        .orElseThrow(
            () ->
                new BadRequestException(
                    "Unknown tag: " + word + " — one of " + String.join(", ", WorkTag.words())));
  }

  private static String blankToNull(String value) {
    return blank(value) ? null : value.trim();
  }

  private static boolean blank(String value) {
    return Objects.requireNonNullElse(value, "").isBlank();
  }

  // --- the registry ----------------------------------------------------------------------------

  /** The archetype registry as it stands, every move naming its gates. */
  public ArchetypeRegistryDocument registry() {
    return ArchetypeRegistryDocument.describe(gates.stream().toList());
  }

  /** The JSON Schema of one write door's payload for one archetype, or a 404. */
  public Map<String, Object> schema(String archetype, String door) {
    Archetype kind;
    try {
      kind = Archetype.valueOf(archetype.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new NotFoundException("No such archetype: " + archetype);
    }
    EntitySchemas.Door named =
        EntitySchemas.Door.parse(door)
            .orElseThrow(
                () ->
                    new NotFoundException(
                        "No schema for door " + door + ": it is create, update or transition"));
    return EntitySchemas.of(kind, named);
  }
}
