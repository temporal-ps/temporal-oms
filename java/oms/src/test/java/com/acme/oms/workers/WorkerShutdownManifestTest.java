package com.acme.oms.workers;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Checks that every Kubernetes worker pod gives the worker drain window room to finish.
 *
 * <p>A worker pod is any manifest under {@code k8s/} with a container named {@code worker}. Each
 * one must set {@code WORKER_SHUTDOWN_DRAIN_SECONDS} and a {@code terminationGracePeriodSeconds}
 * at least {@link #EXIT_BUFFER_SECONDS} larger.
 */
class WorkerShutdownManifestTest {

  static final int EXIT_BUFFER_SECONDS = 10;

  private static final Path K8S_ROOT =
      Path.of("..", "..", "k8s").toAbsolutePath().normalize();
  private static final Pattern WORKER_CONTAINER = Pattern.compile("(?m)^\\s*- name: worker\\s*$");
  private static final Pattern GRACE =
      Pattern.compile("(?m)^\\s*terminationGracePeriodSeconds:\\s*(\\d+)\\s*$");
  private static final Pattern DRAIN =
      Pattern.compile(
          "(?m)^\\s*- name: WORKER_SHUTDOWN_DRAIN_SECONDS\\s*\\n\\s*value:\\s*\"?(\\d+)\"?\\s*$");

  static List<Path> workerManifests() throws IOException {
    try (Stream<Path> paths = Files.walk(K8S_ROOT)) {
      return paths
          .filter(p -> p.toString().endsWith(".yaml"))
          .filter(p -> WORKER_CONTAINER.matcher(read(p)).find())
          .sorted()
          .toList();
    }
  }

  @Test
  void findsEveryWorkerManifest() throws IOException {
    assertThat(workerManifests())
        .extracting(p -> K8S_ROOT.relativize(p).toString())
        .contains(
            "base/apps/deployment-workers.yaml",
            "base/enablements/deployment-workers.yaml",
            "base/fulfillment/deployment-workers.yaml",
            "base/fulfillment/deployment-python-worker.yaml",
            "base/processing/deployment-workers.yaml",
            "base/templates/worker-deployment-template.yaml",
            "base/templates/worker-deployment-crd-template.yaml",
            "processing-versioned/base/temporal-worker-deployment.yaml");
  }

  @ParameterizedTest
  @MethodSource("workerManifests")
  void gracePeriodCoversDrain(Path manifest) {
    String yaml = read(manifest);
    int grace = single(GRACE, yaml, manifest, "terminationGracePeriodSeconds");
    int drain = single(DRAIN, yaml, manifest, "WORKER_SHUTDOWN_DRAIN_SECONDS");

    assertThat(grace)
        .as("%s: terminationGracePeriodSeconds must be >= drain %ds + %ds", manifest, drain, EXIT_BUFFER_SECONDS)
        .isGreaterThanOrEqualTo(drain + EXIT_BUFFER_SECONDS);
  }

  private static int single(Pattern pattern, String yaml, Path manifest, String name) {
    Matcher m = pattern.matcher(yaml);
    assertThat(m.find()).as("%s: missing %s", manifest, name).isTrue();
    int value = Integer.parseInt(m.group(1));
    assertThat(m.find()).as("%s: %s set more than once", manifest, name).isFalse();
    return value;
  }

  private static String read(Path p) {
    try {
      return Files.readString(p);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }
}
