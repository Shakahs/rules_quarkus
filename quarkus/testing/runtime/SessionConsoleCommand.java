package org.junit.platform.console.command;

import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.junit.platform.engine.CancellationToken;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryListener;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.LauncherExecutionRequest;
import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherFactory;

/**
 * Uses JUnit's console parsing, filtering, fail-fast and reporting with one explicit session.
 *
 * <p>This small package bridge uses the launcher-supplier constructor in the pinned JUnit 6
 * console. It does not copy the console implementation. Console listeners belong to one request:
 * registering them on the persistent launcher would write later results into earlier reports.
 */
public final class SessionConsoleCommand implements AutoCloseable {
  private final LauncherSession session = LauncherFactory.openSession();

  public int execute(PrintWriter out, PrintWriter err, String... arguments) {
    CommandFacade command =
        new CommandFacade(
            (discovery, output) ->
                new ConsoleTestExecutor(
                    discovery, output, () -> new RequestLauncher(session.getLauncher())));
    return command.run(arguments, out, err).getExitCode();
  }

  @Override
  public void close() {
    session.close();
  }

  private static final class RequestLauncher implements Launcher {
    private final Launcher delegate;
    private final List<TestExecutionListener> requestListeners = new ArrayList<>();

    private RequestLauncher(Launcher delegate) {
      this.delegate = delegate;
    }

    @Override
    public void registerLauncherDiscoveryListeners(LauncherDiscoveryListener... listeners) {
      delegate.registerLauncherDiscoveryListeners(listeners);
    }

    @Override
    public void registerTestExecutionListeners(TestExecutionListener... listeners) {
      requestListeners.addAll(Arrays.asList(listeners));
    }

    @Override
    public TestPlan discover(LauncherDiscoveryRequest request) {
      return delegate.discover(request);
    }

    @Override
    public void execute(LauncherDiscoveryRequest request, TestExecutionListener... listeners) {
      delegate.execute(request, combineListeners(Arrays.asList(listeners)));
    }

    @Override
    public void execute(TestPlan plan, TestExecutionListener... listeners) {
      delegate.execute(plan, combineListeners(Arrays.asList(listeners)));
    }

    @Override
    public void execute(LauncherExecutionRequest request) {
      List<TestExecutionListener> listeners =
          Arrays.asList(combineListeners(request.getAdditionalTestExecutionListeners()));
      delegate.execute(
          new LauncherExecutionRequest() {
            @Override
            public Optional<TestPlan> getTestPlan() {
              return request.getTestPlan();
            }

            @Override
            public Optional<LauncherDiscoveryRequest> getDiscoveryRequest() {
              return request.getDiscoveryRequest();
            }

            @Override
            public Collection<? extends TestExecutionListener> getAdditionalTestExecutionListeners() {
              return listeners;
            }

            @Override
            public CancellationToken getCancellationToken() {
              return request.getCancellationToken();
            }
          });
    }

    private TestExecutionListener[] combineListeners(
        Collection<? extends TestExecutionListener> additional) {
      List<TestExecutionListener> combined = new ArrayList<>(requestListeners);
      combined.addAll(additional);
      return combined.toArray(TestExecutionListener[]::new);
    }
  }
}
