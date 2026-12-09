package com.acme.oms.workers;

import static org.assertj.core.api.Assertions.assertThat;

import io.temporal.spring.boot.autoconfigure.properties.NonRootNamespaceProperties;
import io.temporal.spring.boot.autoconfigure.properties.TemporalProperties;
import io.temporal.spring.boot.autoconfigure.properties.WorkerProperties;
import io.temporal.spring.boot.autoconfigure.properties.WorkerProperties.CapacityConfigurationProperties;
import io.temporal.spring.boot.autoconfigure.properties.WorkerProperties.PollerConfigurationProperties;
import io.temporal.worker.WorkerOptions;
import io.temporal.worker.tuning.PollerBehavior;
import io.temporal.worker.tuning.PollerBehaviorAutoscaling;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.BindHandler;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.bind.handler.NoUnboundElementsBindHandler;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

/**
 * Checks every worker in each bounded context's {@code acme.*.yaml} against the poller policy in
 * {@code specs/poller-autoscaling/spec.md}.
 *
 * <p>For each poll type a worker uses (workflow classes, activity beans, Nexus service beans), the
 * worker must declare its slot count and {@code PollerBehaviorAutoscaling} with explicit minimum,
 * initial, and maximum, and the maximum must not exceed slots / 4 (activity, Nexus) or slots / 8
 * (workflow, which runs separate sticky and normal pools on one slot supplier). Every key under
 * {@code spring.temporal} must bind, because the starter ignores unknown keys at runtime.
 */
class WorkerCapacityPolicyTest {

  private static final Path JAVA_ROOT = Path.of("..").toAbsolutePath().normalize();

  /** Workflow classes bind to {@code Class<?>}, which this module cannot load. */
  private static final Pattern WORKFLOW_CLASSES_KEY =
      Pattern.compile("^(spring\\.temporal\\.(?:namespaces\\[\\d+]\\.)?workers\\[\\d+])\\.workflow-classes.*");

  static Stream<Path> workerConfigs() throws IOException {
    try (Stream<Path> paths = Files.walk(JAVA_ROOT, 6)) {
      return paths
          .filter(p -> p.toString().contains("-core/src/main/resources/"))
          .filter(p -> p.getFileName().toString().matches("acme\\..+\\.ya?ml"))
          .sorted()
          .toList()
          .stream();
    }
  }

  @Test
  void findsEveryBoundedContextConfig() throws IOException {
    assertThat(workerConfigs().map(p -> p.getFileName().toString()))
        .contains(
            "acme.apps.yaml",
            "acme.apps-unversioned.yaml",
            "acme.processing.yaml",
            "acme.processing-unversioned.yaml",
            "acme.fulfillment.yaml",
            "acme.fulfillment-unversioned.yaml",
            "acme.enablements.yaml");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("workerConfigs")
  void workerConfigFollowsPollerPolicy(Path yaml) {
    assertThat(violations(yaml)).isEmpty();
  }

  @Test
  void compliantFixturePasses(@TempDir Path dir) throws IOException {
    assertThat(violations(fixture(dir, COMPLIANT))).isEmpty();
  }

  @Test
  void flagsPollerConfigOutsideCapacity(@TempDir Path dir) throws IOException {
    String yaml =
        """
        spring.temporal:
          workers:
            - task-queue: q
              activity-beans: [a]
              activity-task-pollers-configuration:
                poller-behavior-autoscaling:
                  max-concurrent-task-pollers: 10
              capacity:
                max-concurrent-activity-executors: 200
                activity-task-pollers-configuration:
                  poller-behavior-autoscaling:
                    min-concurrent-task-pollers: 5
                    initial-concurrent-task-pollers: 5
                    max-concurrent-task-pollers: 50
        """;
    assertThat(violations(fixture(dir, yaml)))
        .singleElement()
        .asString()
        .contains("keys are not bound")
        .contains("workers[0].activity-task-pollers-configuration");
  }

  @Test
  void flagsWorkflowMaximumAboveSlotsOverEight(@TempDir Path dir) throws IOException {
    String yaml = COMPLIANT.replace("max-concurrent-task-pollers: 25", "max-concurrent-task-pollers: 50");
    assertThat(violations(fixture(dir, yaml)))
        .containsExactly("fixture.yaml worker 'q': workflow maximum 50 > slots / 8 (25)");
  }

  @Test
  void flagsActivityMaximumAboveSlotsOverFour(@TempDir Path dir) throws IOException {
    String yaml = COMPLIANT.replace("max-concurrent-activity-executors: 200", "max-concurrent-activity-executors: 100");
    assertThat(violations(fixture(dir, yaml)))
        .containsExactly("fixture.yaml worker 'q': activity maximum 50 > slots / 4 (25)");
  }

  @Test
  void flagsUndeclaredSlotsAndBehavior(@TempDir Path dir) throws IOException {
    String yaml =
        """
        spring.temporal:
          workers:
            - task-queue: q
              nexus-service-beans: [n]
        """;
    assertThat(violations(fixture(dir, yaml)))
        .containsExactly(
            "fixture.yaml worker 'q': nexus slots are not declared",
            "fixture.yaml worker 'q': nexus poller behavior is not autoscaling");
  }

  @Test
  void flagsLegacyPollerCount(@TempDir Path dir) throws IOException {
    String yaml =
        """
        spring.temporal:
          workers:
            - task-queue: q
              activity-beans: [a]
              capacity:
                max-concurrent-activity-executors: 200
                max-concurrent-activity-task-pollers: 10
        """;
    assertThat(violations(fixture(dir, yaml)))
        .containsExactly("fixture.yaml worker 'q': activity poller behavior is not autoscaling");
  }

  @Test
  void flagsAutoscalingWithoutExplicitBounds(@TempDir Path dir) throws IOException {
    String yaml =
        """
        spring.temporal:
          workers:
            - task-queue: q
              activity-beans: [a]
              capacity:
                max-concurrent-activity-executors: 200
                activity-task-pollers-configuration:
                  poller-behavior-autoscaling:
                    enabled: true
        """;
    assertThat(violations(fixture(dir, yaml)))
        .containsExactly(
            "fixture.yaml worker 'q': activity autoscaling must set minimum, initial, and maximum");
  }

  private static final String COMPLIANT =
      """
      spring.temporal:
        workers:
          - task-queue: q
            workflow-classes:
              - com.example.NotLoaded
            activity-beans: [a]
            capacity:
              max-concurrent-workflow-task-executors: 200
              max-concurrent-activity-executors: 200
              workflow-task-pollers-configuration:
                poller-behavior-autoscaling:
                  min-concurrent-task-pollers: 5
                  initial-concurrent-task-pollers: 5
                  max-concurrent-task-pollers: 25
              activity-task-pollers-configuration:
                poller-behavior-autoscaling:
                  min-concurrent-task-pollers: 5
                  initial-concurrent-task-pollers: 5
                  max-concurrent-task-pollers: 50
      """;

  private static Path fixture(Path dir, String yaml) throws IOException {
    return Files.writeString(dir.resolve("fixture.yaml"), yaml);
  }

  /** Returns one message per policy violation in {@code yaml}; empty when the file complies. */
  static List<String> violations(Path yaml) {
    String file = yaml.getFileName().toString();
    Set<String> workflowWorkers = new HashSet<>();
    StandardEnvironment env = new StandardEnvironment();
    env.getPropertySources().addFirst(withoutWorkflowClasses(load(yaml), workflowWorkers));
    Binder binder =
        new Binder(ConfigurationPropertySources.get(env), new PropertySourcesPlaceholdersResolver(env));

    TemporalProperties props;
    try {
      props =
          binder
              .bind(
                  "spring.temporal",
                  Bindable.of(TemporalProperties.class),
                  new NoUnboundElementsBindHandler(BindHandler.DEFAULT))
              .orElse(null);
    } catch (BindException e) {
      return List.of(file + ": spring.temporal keys are not bound: " + rootMessage(e));
    }
    if (props == null) {
      return List.of();
    }

    List<String> violations = new ArrayList<>();
    checkWorkers(file, "spring.temporal", props.getWorkers(), workflowWorkers, violations);
    List<NonRootNamespaceProperties> namespaces =
        props.getNamespaces() == null ? List.of() : props.getNamespaces();
    for (int n = 0; n < namespaces.size(); n++) {
      checkWorkers(
          file,
          "spring.temporal.namespaces[" + n + "]",
          namespaces.get(n).getWorkers(),
          workflowWorkers,
          violations);
    }
    return violations;
  }

  private static void checkWorkers(
      String file,
      String prefix,
      List<WorkerProperties> workers,
      Set<String> workflowWorkers,
      List<String> violations) {
    if (workers == null) {
      return;
    }
    for (int i = 0; i < workers.size(); i++) {
      WorkerProperties worker = workers.get(i);
      String label = file + " worker '" + worker.getTaskQueue() + "'";
      WorkerOptions options;
      try {
        options = workerOptions(worker);
      } catch (IllegalArgumentException e) {
        violations.add(label + ": " + e.getMessage());
        continue;
      }
      CapacityConfigurationProperties cap = worker.getCapacity();
      if (workflowWorkers.contains(prefix + ".workers[" + i + "]")) {
        checkPool(
            violations,
            label,
            "workflow",
            options.getWorkflowTaskPollersBehavior(),
            cap == null ? null : cap.getMaxConcurrentWorkflowTaskExecutors(),
            cap == null ? null : cap.getWorkflowTaskPollersConfiguration(),
            8);
      }
      if (notEmpty(worker.getActivityBeans())) {
        checkPool(
            violations,
            label,
            "activity",
            options.getActivityTaskPollersBehavior(),
            cap == null ? null : cap.getMaxConcurrentActivityExecutors(),
            cap == null ? null : cap.getActivityTaskPollersConfiguration(),
            4);
      }
      if (notEmpty(worker.getNexusServiceBeans())) {
        checkPool(
            violations,
            label,
            "nexus",
            options.getNexusTaskPollersBehavior(),
            cap == null ? null : cap.getMaxConcurrentNexusTasksExecutors(),
            cap == null ? null : cap.getNexusTaskPollersConfiguration(),
            4);
      }
    }
  }

  private static void checkPool(
      List<String> violations,
      String label,
      String pollType,
      PollerBehavior behavior,
      Integer slots,
      PollerConfigurationProperties declared,
      int divisor) {
    if (slots == null) {
      violations.add(label + ": " + pollType + " slots are not declared");
    }
    if (!(behavior instanceof PollerBehaviorAutoscaling autoscaling)) {
      violations.add(label + ": " + pollType + " poller behavior is not autoscaling");
      return;
    }
    var bounds = declared.getPollerBehaviorAutoscaling();
    if (bounds.getMinConcurrentTaskPollers() == null
        || bounds.getInitialConcurrentTaskPollers() == null
        || bounds.getMaxConcurrentTaskPollers() == null) {
      violations.add(label + ": " + pollType + " autoscaling must set minimum, initial, and maximum");
      return;
    }
    if (slots != null && autoscaling.getMaxConcurrentTaskPollers() > slots / divisor) {
      violations.add(
          String.format(
              "%s: %s maximum %d > slots / %d (%d)",
              label, pollType, autoscaling.getMaxConcurrentTaskPollers(), divisor, slots / divisor));
    }
  }

  private static List<PropertySource<?>> load(Path yaml) {
    try {
      return new YamlPropertySourceLoader()
          .load(yaml.getFileName().toString(), new FileSystemResource(yaml));
    } catch (IOException e) {
      throw new IllegalStateException("Cannot read " + yaml, e);
    }
  }

  /**
   * Merges the YAML documents into one property source without workflow-class keys, and records the
   * worker paths that declared workflow classes in {@code workflowWorkers}.
   */
  private static MapPropertySource withoutWorkflowClasses(
      List<PropertySource<?>> sources, Set<String> workflowWorkers) {
    Map<String, Object> merged = new LinkedHashMap<>();
    for (PropertySource<?> source : sources) {
      for (String name : ((EnumerablePropertySource<?>) source).getPropertyNames()) {
        Matcher m = WORKFLOW_CLASSES_KEY.matcher(name);
        if (m.matches()) {
          workflowWorkers.add(m.group(1));
        } else {
          merged.putIfAbsent(name, source.getProperty(name));
        }
      }
    }
    return new MapPropertySource("worker-config", merged);
  }

  /** Builds options with the starter's own {@code WorkerOptionsTemplate}, which is package-private. */
  private static WorkerOptions workerOptions(WorkerProperties worker) {
    try {
      Class<?> template =
          Class.forName("io.temporal.spring.boot.autoconfigure.template.WorkerOptionsTemplate");
      Constructor<?> ctor =
          template.getDeclaredConstructor(
              String.class, String.class, WorkerProperties.class, List.class);
      ctor.setAccessible(true);
      Method create = template.getDeclaredMethod("createWorkerOptions");
      create.setAccessible(true);
      return (WorkerOptions)
          create.invoke(ctor.newInstance(worker.getTaskQueue(), worker.getTaskQueue(), worker, null));
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof IllegalArgumentException iae) {
        throw iae;
      }
      throw new IllegalStateException(e.getCause());
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("WorkerOptionsTemplate API changed", e);
    }
  }

  private static boolean notEmpty(Collection<?> c) {
    return c != null && !c.isEmpty();
  }

  private static String rootMessage(Throwable t) {
    while (t.getCause() != null) {
      t = t.getCause();
    }
    return t.getMessage();
  }
}
