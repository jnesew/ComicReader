package io.github.jnesew.comicviewer.bench;

/** Source archives and plain Gradle builds have no historical renderer. Never substitute current. */
final class OriginRunner extends BenchRunner {
    static final String REVISION = "";
    OriginRunner(BenchBatch batch) {
        super(batch);
        throw new UnsupportedOperationException("Build with scripts/build-render-bench.sh for origin comparisons");
    }
}
