package io.github.sunjirapath.dak.maven;

import io.github.sunjirapath.dak.core.ArtifactId;
import io.github.sunjirapath.dak.core.Classifier;
import io.github.sunjirapath.dak.core.ClassReferenceScanner;
import io.github.sunjirapath.dak.core.DynamicRegistrations;
import io.github.sunjirapath.dak.core.ProbeReport;
import io.github.sunjirapath.dak.core.Reports;
import io.github.sunjirapath.dak.core.Verdict;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import javax.inject.Inject;
import org.apache.maven.RepositoryUtils;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Dependency;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;
import org.apache.maven.shared.dependency.analyzer.DependencyUsage;
import org.apache.maven.shared.dependency.analyzer.ProjectDependencyAnalysis;
import org.apache.maven.shared.dependency.analyzer.ProjectDependencyAnalyzer;
import org.apache.maven.shared.dependency.analyzer.ProjectDependencyAnalyzerException;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.ArtifactTypeRegistry;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.collection.DependencyCollectionException;
import org.eclipse.aether.graph.DependencyNode;

/**
 * Classifies every declared dependency by joining the default bytecode analysis, the resolved dependency
 * graph and the spring-probe reports written during the tests.
 */
@Mojo(name = "analyze", defaultPhase = LifecyclePhase.VERIFY,
        requiresDependencyResolution = ResolutionScope.TEST, threadSafe = true)
public class AnalyzeMojo extends AbstractMojo {

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(defaultValue = "${session}", readonly = true, required = true)
    private MavenSession session;

    /** Fail on unused candidates or incomplete runtime evidence. */
    @Parameter(property = "dak.failOnUnused", defaultValue = "false")
    private boolean failOnUnused;

    /** {@code groupId:artifactId} patterns ({@code *} wildcard) never reported as unused. */
    @Parameter
    private List<String> ignored = List.of();

    /** Starters whose matched auto-configuration counts as usage, on top of the built-in list. */
    @Parameter
    private List<String> sideEffectStarters = List.of();

    /** Report on test-scope dependencies too. */
    @Parameter(property = "dak.includeTestScope", defaultValue = "false")
    private boolean includeTestScope;

    /** Report base directory; reactors add groupId/artifactId. The property overrides probe and report directories. */
    @Parameter(property = "dak.outputDirectory", defaultValue = "${project.build.directory}/dependency-analyze-kit")
    private File outputDirectory;

    /** Match the probe's default even when the Maven build or report directory is customized. */
    @Parameter(property = "dak.outputDirectory", defaultValue = "${project.basedir}/target/dependency-analyze-kit")
    private File probeDirectory;

    @Parameter(property = "dak.skip", defaultValue = "false")
    private boolean skip;

    private final ProjectDependencyAnalyzer analyzer;
    private final RepositorySystem repositorySystem;
    private final List<String> analysisProblems = new ArrayList<>();

    @Inject
    public AnalyzeMojo(ProjectDependencyAnalyzer analyzer, RepositorySystem repositorySystem) {
        this.analyzer = analyzer;
        this.repositorySystem = repositorySystem;
    }

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        if (skip || "pom".equals(project.getPackaging())) {
            return;
        }
        try {
            analysisProblems.clear();
            List<ProbeReport> probes = readProbes(locations());
            List<Classifier.Declared> declared = project.getDependencies().stream()
                    .filter(d -> includeTestScope || !"test".equals(d.getScope()))
                    .map(d -> new Classifier.Declared(new ArtifactId(d.getGroupId(), d.getArtifactId()),
                            d.getScope() == null ? "compile" : d.getScope()))
                    .distinct()
                    .toList();
            Set<ArtifactId> modules = new HashSet<>();
            for (MavenProject p : session.getAllProjects()) {
                if (p != project) modules.add(new ArtifactId(p.getGroupId(), p.getArtifactId()));
            }
            Map<ArtifactId, List<Path>> jars = jars();
            Map<ArtifactId, List<Path>> declaredJars = new LinkedHashMap<>(jars);
            declaredJars.keySet().retainAll(declared.stream().map(Classifier.Declared::id).toList());
            Classifier.Analysis analysis = new Classifier(ignored, sideEffectStarters, modules)
                    .analyze(declared, owners(project.getDependencies(), closures()), bytecode(jars), probes,
                            analysisProblems, DynamicRegistrations.scanAll(declaredJars));
            List<Classifier.Result> results = analysis.results();

            Reports.table(results).lines().forEach(getLog()::info);
            // A reactor may use one absolute output directory; never overwrite another module's report.
            File reportDirectory = session.getAllProjects().size() > 1
                    ? moduleReportDirectory(outputDirectory.toPath(), project.getGroupId(), project.getArtifactId()).toFile()
                    : outputDirectory;
            File report = new File(reportDirectory, "report.json");
            Reports.write(report.toPath(), Reports.json(results, probes, analysis.problems()));
            getLog().info("Report: " + report + " (" + probes.size() + " probe report(s))");

            long unused = results.stream().filter(r -> r.verdict() == Verdict.UNUSED_CANDIDATE).count();
            if (failOnUnused && !Reports.incompleteReasons(results, probes, analysis.problems()).isEmpty()) {
                throw new MojoFailureException("Incomplete dependency analysis: current full-context probe evidence required; see " + report);
            }
            if (failOnUnused && unused > 0) {
                throw new MojoFailureException(unused + " unused dependency candidate(s); see " + report);
            }
        } catch (IOException | ProjectDependencyAnalyzerException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        }
    }

    static Path moduleReportDirectory(Path base, String group, String artifact) throws IOException {
        for (String segment : List.of(group, artifact)) {
            if (segment.equals(".") || segment.equals("..") || segment.contains("/") || segment.contains("\\")
                    || segment.contains(":")) throw new IOException("Unsafe module report coordinate");
        }
        return base.resolve(group).resolve(artifact);
    }

    /** Artifacts referenced from project classes (main and test), with the referenced class names. */
    private Map<ArtifactId, Set<String>> bytecode(Map<ArtifactId, List<Path>> jars) throws ProjectDependencyAnalyzerException, IOException {
        ProjectDependencyAnalysis analysis = analyzer.analyze(project, null);
        Map<ArtifactId, Set<String>> out = new HashMap<>();
        for (Map<Artifact, Set<DependencyUsage>> m : List.of(analysis.getUsedDeclaredArtifactsWithUsages(),
                analysis.getUsedUndeclaredArtifactsWithUsages())) {
            m.forEach((a, usages) -> usages.forEach(u ->
                    out.computeIfAbsent(id(a), k -> new TreeSet<>()).add(u.getDependencyClass())));
        }
        try {
            Set<String> attributed = new HashSet<>();
            out.values().forEach(attributed::addAll);
            annotationReferences(attributed, jars).forEach((artifact, classes) ->
                    out.computeIfAbsent(artifact, k -> new TreeSet<>()).addAll(classes));
        } catch (IOException e) {
            if (failOnUnused) throw e;
            analysisProblems.add("Annotation reference scan failed");
            getLog().warn("Could not scan annotation type references; dependency analysis is incomplete");
        }
        return out;
    }

    /**
     * Supplements maven-dependency-analyzer with references kept only in class metadata, notably annotations.
     * Annotations such as {@code @EnableFeignClients} are starter usage even though they are not instructions in a
     * method body, and therefore are not always reported by the default analyzer.
     */
    private Map<ArtifactId, Set<String>> annotationReferences(Set<String> attributed, Map<ArtifactId, List<Path>> jars) throws IOException {
        Set<String> references = ClassReferenceScanner.scan(List.of(
                Path.of(project.getBuild().getOutputDirectory()), Path.of(project.getBuild().getTestOutputDirectory())));
        references.removeAll(attributed);
        return ClassReferenceScanner.ownersAll(references, jars);
    }

    /** Every resolved jar of each dependency: one declared with several classifiers (e.g. its test-jar) has several. */
    private Map<ArtifactId, List<Path>> jars() {
        Map<ArtifactId, List<Path>> jars = new LinkedHashMap<>();
        for (Artifact artifact : project.getArtifacts()) {
            File file = artifact.getFile();
            if (file != null && file.isFile() && file.getName().endsWith(".jar")) {
                jars.computeIfAbsent(id(artifact), k -> new ArrayList<>()).add(file.toPath());
            }
        }
        return jars;
    }

    /**
     * Each declaration's own transitive closure, in the order of {@code project.getDependencies()}, collected
     * separately so that an artifact reachable from two declared dependencies is seen under both (a single
     * conflict-resolved tree keeps only one path).
     */
    private List<Set<ArtifactId>> closures() throws MojoExecutionException {
        ArtifactTypeRegistry types = session.getRepositorySession().getArtifactTypeRegistry();
        List<org.eclipse.aether.graph.Dependency> managed = project.getDependencyManagement() == null ? List.of()
                : project.getDependencyManagement().getDependencies().stream()
                        .map(d -> RepositoryUtils.toDependency(d, types)).toList();
        List<Set<ArtifactId>> closures = new ArrayList<>();
        for (Dependency d : project.getDependencies()) {
            CollectRequest request = new CollectRequest()
                    .setRoot(RepositoryUtils.toDependency(d, types))
                    .setManagedDependencies(managed)
                    .setRepositories(project.getRemoteProjectRepositories());
            DependencyNode root;
            try {
                root = repositorySystem.collectDependencies(session.getRepositorySession(), request).getRoot();
            } catch (DependencyCollectionException e) {
                if (failOnUnused) throw new MojoExecutionException("Incomplete dependency graph for " + d.getManagementKey(), e);
                analysisProblems.add("Partial dependency graph for " + d.getManagementKey());
                getLog().warn("Partial dependency graph for " + d.getManagementKey() + ": " + e.getMessage());
                root = e.getResult().getRoot();
            }
            Set<ArtifactId> closure = new HashSet<>();
            collect(root, closure);
            closures.add(closure);
        }
        return closures;
    }

    /**
     * Owners of the artifacts the declarations reach ({@link Classifier#owners}). Every owner found with each
     * dependency's scope taken from all of its declarations (a dependency declared test anywhere counts as test) is
     * kept. Artifacts that rule leaves without an owner are then given one with each claim scoped by the declaration
     * that makes it: a module declared compile and again as its test-jar claims what its compile declaration reaches
     * as compile and what only its test-jar reaches as test. So a second declaration only adds owners, never moves or
     * removes one.
     *
     * @param closures each declaration's closure, in the order of {@code declarations}
     */
    static Map<ArtifactId, ArtifactId> owners(List<Dependency> declarations, List<Set<ArtifactId>> closures) {
        Map<ArtifactId, Set<ArtifactId>> reached = new LinkedHashMap<>();
        Map<ArtifactId, Map<ArtifactId, Integer>> claims = new HashMap<>();
        Set<ArtifactId> test = new HashSet<>();
        Set<ArtifactId> runtime = new HashSet<>();
        for (int i = 0; i < declarations.size(); i++) {
            Dependency d = declarations.get(i);
            ArtifactId id = new ArtifactId(d.getGroupId(), d.getArtifactId());
            reached.computeIfAbsent(id, k -> new HashSet<>()).addAll(closures.get(i));
            Map<ArtifactId, Integer> scopes = claims.computeIfAbsent(id, k -> new HashMap<>());
            closures.get(i).forEach(a -> scopes.merge(a, breadth(d.getScope()), Math::max));
            if ("test".equals(d.getScope())) {
                test.add(id);
            }
            if ("runtime".equals(d.getScope())) {
                runtime.add(id);
            }
        }
        Map<ArtifactId, ArtifactId> owners = new HashMap<>(
                Classifier.owners(reached, (d, a) -> claims.get(d).get(a) == 0, (d, a) -> claims.get(d).get(a) == 1));
        owners.putAll(Classifier.owners(reached, test, runtime));
        return owners;
    }

    /** test, then runtime, then everything the main code compiles against (compile, provided, system). */
    private static int breadth(String scope) {
        return "test".equals(scope) ? 0 : "runtime".equals(scope) ? 1 : 2;
    }

    private static void collect(DependencyNode node, Set<ArtifactId> into) {
        if (node == null) {
            return;
        }
        if (node.getArtifact() != null) {
            into.add(new ArtifactId(node.getArtifact().getGroupId(), node.getArtifact().getArtifactId()));
        }
        // a collect rooted at a dependency keeps that dependency's optional children; the project never gets them
        node.getChildren().stream().filter(c -> c.getDependency() == null || !c.getDependency().isOptional())
                .forEach(c -> collect(c, into));
    }

    /** Real jar or classes-directory path to artifact; the project's own output maps to PROJECT. */
    private Map<String, ArtifactId> locations() throws IOException {
        Map<String, ArtifactId> out = new HashMap<>();
        for (Artifact a : project.getArtifacts()) {
            if (a.getFile() != null) {
                out.put(ProbeReport.location(a.getFile().toPath()), id(a));
            }
        }
        out.put(ProbeReport.location(Path.of(project.getBuild().getOutputDirectory())), ArtifactId.PROJECT);
        out.put(ProbeReport.location(Path.of(project.getBuild().getTestOutputDirectory())), ArtifactId.PROJECT);
        return out;
    }

    /** Probe files from this build only: older ones belong to a previous run and may describe other code. */
    private List<ProbeReport> readProbes(Map<String, ArtifactId> locations) throws IOException {
        List<ProbeReport> probes = new ArrayList<>();
        File[] files = probeDirectory.listFiles((dir, name) -> name.startsWith("context-") && name.endsWith(".json"));
        long since = session.getStartTime().getTime();
        int stale = 0;
        for (File f : files == null ? new File[0] : files) {
            if (f.lastModified() >= since) {
                ProbeReport probe;
                try {
                    probe = ProbeReport.read(f.toPath(), locations::get, analysisProblems);
                } catch (ProbeReport.CaptureFailed failed) {
                    // A context of this build that the probe could not capture: the other contexts are not the whole story.
                    if (!failed.belongsTo(project.getBasedir().toPath())) {
                        getLog().warn("Skipping probe failure marker with missing or foreign module identity: " + f);
                    } else if (failed.capturedAt() < since) {
                        stale++;
                        getLog().debug("Skipping probe failure marker from before this build: " + f);
                    } else {
                        analysisProblems.add(failed.getMessage());
                        getLog().warn(failed.getMessage());
                    }
                    continue;
                } catch (IOException e) {
                    analysisProblems.add("Invalid probe report; runtime evidence incomplete");
                    getLog().warn("Invalid probe report; runtime evidence incomplete");
                    continue;
                }
                if (probe.belongsTo(project.getBasedir().toPath())) {
                    if (probe.capturedAt() >= since) {
                        probes.add(probe);
                    } else {
                        stale++;
                        getLog().debug("Skipping probe captured before this build: " + f);
                    }
                } else {
                    getLog().warn("Skipping probe report with missing or foreign module identity: " + f);
                }
            } else {
                getLog().debug("Skipping stale probe report " + f);
                stale++;
            }
        }
        if (stale > 0) {
            getLog().warn("Skipped " + stale + " probe report(s) in " + probeDirectory + " from an earlier build;"
                    + " run the tests in the same Maven invocation, e.g. mvn test dependency-analyze-kit:analyze");
        }
        return probes;
    }

    private static ArtifactId id(Artifact a) {
        return new ArtifactId(a.getGroupId(), a.getArtifactId());
    }
}
