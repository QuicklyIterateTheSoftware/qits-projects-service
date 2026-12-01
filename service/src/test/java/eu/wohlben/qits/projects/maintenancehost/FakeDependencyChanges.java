package eu.wohlben.qits.projects.maintenancehost;

import eu.wohlben.qits.projects.control.DependencyChanges;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The suite's {@link DependencyChanges}: an ordinary bean, which beats the {@code @DefaultBean}
 * {@link HttpDependencyChanges}, so no test dials qits-maintenance. It knows no bump until a test
 * scripts one ({@link #record}), so a sha asked about is simply left out — qits-maintenance's own
 * answer for a commit no bump pushed — or answers {@link #unreachable} once told to.
 */
@ApplicationScoped
public class FakeDependencyChanges implements DependencyChanges {

  private final Map<String, Commit> commits = new ConcurrentHashMap<>();

  private volatile String failure;

  /** Answers {@code commit} whenever its sha is asked about. */
  public void record(Commit commit) {
    commits.put(commit.sha(), commit);
  }

  /** Answers every call with this failure. */
  public void unreachable(String reason) {
    failure = reason;
  }

  public void reset() {
    commits.clear();
    failure = null;
  }

  @Override
  public Answer of(List<String> shas) {
    if (failure != null) {
      return Answer.failed(failure);
    }
    return Answer.of(shas.stream().map(commits::get).filter(c -> c != null).toList());
  }
}
