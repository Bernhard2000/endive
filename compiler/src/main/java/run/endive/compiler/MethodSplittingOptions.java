package run.endive.compiler;

import java.util.Objects;

/**
 * Configuration options for Endive's profile-guided and size-aware {@code MethodSplitter}.
 *
 * <p>When {@link #executionProfile()} is provided, partitioning uses exact block and edge execution
 * counts; otherwise structural, liveness, sparse-switch, and glue optimizations still apply.
 */
public final class MethodSplittingOptions {

    private static final int DEFAULT_HUGE_METHOD_LIMIT =
            Math.min(Integer.getInteger("endive.hugeMethodLimit", 8000), 48000);
    private static final int DEFAULT_COLD_CHUNK_LIMIT = 48000;

    private final boolean enabled;
    private final int hugeMethodLimit;
    private final int coldChunkLimit;
    private final int inlineLimit;
    private final double inlineHeat;
    private final int maxMemorySites;
    private final boolean residentHotChunk;
    private final boolean exitSpecificStoreBacks;
    private final boolean perEntryLoads;
    private final int maxChainedEntries;
    private final boolean sparseSwitchLowering;
    private final boolean dispatchHubThreading;
    private final boolean coldDmlSplitting;
    private final ExecutionProfile executionProfile;

    private MethodSplittingOptions(
            boolean enabled,
            int hugeMethodLimit,
            int coldChunkLimit,
            int inlineLimit,
            double inlineHeat,
            int maxMemorySites,
            boolean residentHotChunk,
            boolean exitSpecificStoreBacks,
            boolean perEntryLoads,
            int maxChainedEntries,
            boolean sparseSwitchLowering,
            boolean dispatchHubThreading,
            boolean coldDmlSplitting,
            ExecutionProfile executionProfile) {
        this.enabled = enabled;
        this.hugeMethodLimit = hugeMethodLimit;
        this.coldChunkLimit = coldChunkLimit;
        this.inlineLimit = inlineLimit;
        this.inlineHeat = inlineHeat;
        this.maxMemorySites = maxMemorySites;
        this.residentHotChunk = residentHotChunk;
        this.exitSpecificStoreBacks = exitSpecificStoreBacks;
        this.perEntryLoads = perEntryLoads;
        this.maxChainedEntries = maxChainedEntries;
        this.sparseSwitchLowering = sparseSwitchLowering;
        this.dispatchHubThreading = dispatchHubThreading;
        this.coldDmlSplitting = coldDmlSplitting;
        this.executionProfile = executionProfile;
    }

    public static MethodSplittingOptions disabled() {
        return builder().withEnabled(false).build();
    }

    public static MethodSplittingOptions defaults() {
        return builder().withEnabled(true).build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public boolean enabled() {
        return enabled;
    }

    public int hugeMethodLimit() {
        return hugeMethodLimit;
    }

    public int coldChunkLimit() {
        return coldChunkLimit;
    }

    public int inlineLimit() {
        return inlineLimit;
    }

    public double inlineHeat() {
        return inlineHeat;
    }

    public int maxMemorySites() {
        return maxMemorySites;
    }

    public boolean residentHotChunk() {
        return residentHotChunk;
    }

    public boolean exitSpecificStoreBacks() {
        return exitSpecificStoreBacks;
    }

    public boolean perEntryLoads() {
        return perEntryLoads;
    }

    public int maxChainedEntries() {
        return maxChainedEntries;
    }

    public boolean sparseSwitchLowering() {
        return sparseSwitchLowering;
    }

    public boolean dispatchHubThreading() {
        return dispatchHubThreading;
    }

    public boolean coldDmlSplitting() {
        return coldDmlSplitting;
    }

    public ExecutionProfile executionProfile() {
        return executionProfile;
    }

    public Builder toBuilder() {
        return new Builder()
                .withEnabled(enabled)
                .withHugeMethodLimit(hugeMethodLimit)
                .withColdChunkLimit(coldChunkLimit)
                .withInlineLimit(inlineLimit)
                .withInlineHeat(inlineHeat)
                .withMaxMemorySites(maxMemorySites)
                .withResidentHotChunk(residentHotChunk)
                .withExitSpecificStoreBacks(exitSpecificStoreBacks)
                .withPerEntryLoads(perEntryLoads)
                .withMaxChainedEntries(maxChainedEntries)
                .withSparseSwitchLowering(sparseSwitchLowering)
                .withDispatchHubThreading(dispatchHubThreading)
                .withColdDmlSplitting(coldDmlSplitting)
                .withExecutionProfile(executionProfile);
    }

    /** Stable cache key suffix capturing active splitting options and profile fingerprint. */
    public String cacheKeySuffix() {
        if (!enabled) {
            return "";
        }
        return "split-"
                + hugeMethodLimit
                + "-"
                + coldChunkLimit
                + "-"
                + inlineLimit
                + "-"
                + Double.doubleToLongBits(inlineHeat)
                + "-"
                + maxMemorySites
                + "-"
                + (residentHotChunk ? 1 : 0)
                + (exitSpecificStoreBacks ? 1 : 0)
                + (perEntryLoads ? 1 : 0)
                + maxChainedEntries
                + (sparseSwitchLowering ? 1 : 0)
                + (dispatchHubThreading ? 1 : 0)
                + (coldDmlSplitting ? 1 : 0)
                + "-"
                + (executionProfile != null ? executionProfile.fingerprint() : "noprofile");
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof MethodSplittingOptions)) {
            return false;
        }
        MethodSplittingOptions other = (MethodSplittingOptions) obj;
        return enabled == other.enabled
                && hugeMethodLimit == other.hugeMethodLimit
                && coldChunkLimit == other.coldChunkLimit
                && inlineLimit == other.inlineLimit
                && Double.compare(inlineHeat, other.inlineHeat) == 0
                && maxMemorySites == other.maxMemorySites
                && residentHotChunk == other.residentHotChunk
                && exitSpecificStoreBacks == other.exitSpecificStoreBacks
                && perEntryLoads == other.perEntryLoads
                && maxChainedEntries == other.maxChainedEntries
                && sparseSwitchLowering == other.sparseSwitchLowering
                && dispatchHubThreading == other.dispatchHubThreading
                && coldDmlSplitting == other.coldDmlSplitting
                && Objects.equals(
                        executionProfile != null ? executionProfile.fingerprint() : null,
                        other.executionProfile != null
                                ? other.executionProfile.fingerprint()
                                : null);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                enabled,
                hugeMethodLimit,
                coldChunkLimit,
                inlineLimit,
                inlineHeat,
                maxMemorySites,
                residentHotChunk,
                exitSpecificStoreBacks,
                perEntryLoads,
                maxChainedEntries,
                sparseSwitchLowering,
                dispatchHubThreading,
                coldDmlSplitting,
                executionProfile != null ? executionProfile.fingerprint() : null);
    }

    public static final class Builder {
        private boolean enabled = true;
        private int hugeMethodLimit = DEFAULT_HUGE_METHOD_LIMIT;
        private int coldChunkLimit = DEFAULT_COLD_CHUNK_LIMIT;
        private int inlineLimit;
        private double inlineHeat = 0.01;
        private int maxMemorySites;
        private boolean residentHotChunk = true;
        private boolean exitSpecificStoreBacks = true;
        private boolean perEntryLoads = true;
        private int maxChainedEntries = 4;
        private boolean sparseSwitchLowering = true;
        private boolean dispatchHubThreading;
        private boolean coldDmlSplitting;
        private ExecutionProfile executionProfile;

        private Builder() {}

        public Builder withEnabled(boolean enabled) {
            this.enabled = enabled;
            return this;
        }

        public Builder withHugeMethodLimit(int hugeMethodLimit) {
            if (hugeMethodLimit < 512 || hugeMethodLimit > 48000) {
                throw new IllegalArgumentException(
                        "hugeMethodLimit must be in 512..48000: " + hugeMethodLimit);
            }
            this.hugeMethodLimit = hugeMethodLimit;
            return this;
        }

        public Builder withColdChunkLimit(int coldChunkLimit) {
            if (coldChunkLimit != 0 && (coldChunkLimit < 1024 || coldChunkLimit > 60000)) {
                throw new IllegalArgumentException(
                        "coldChunkLimit must be 0 or in 1024..60000: " + coldChunkLimit);
            }
            this.coldChunkLimit = coldChunkLimit;
            return this;
        }

        public Builder withInlineLimit(int inlineLimit) {
            if (inlineLimit != 0 && (inlineLimit < 1000 || inlineLimit > 8000)) {
                throw new IllegalArgumentException(
                        "inlineLimit must be 0 or in 1000..8000: " + inlineLimit);
            }
            this.inlineLimit = inlineLimit;
            return this;
        }

        public Builder withInlineHeat(double inlineHeat) {
            if (inlineHeat < 0.0 || inlineHeat > 1.0) {
                throw new IllegalArgumentException(
                        "inlineHeat must be in 0.0..1.0: " + inlineHeat);
            }
            this.inlineHeat = inlineHeat;
            return this;
        }

        public Builder withMaxMemorySites(int maxMemorySites) {
            if (maxMemorySites < 0) {
                throw new IllegalArgumentException("maxMemorySites must be >= 0");
            }
            this.maxMemorySites = maxMemorySites;
            return this;
        }

        public Builder withResidentHotChunk(boolean residentHotChunk) {
            this.residentHotChunk = residentHotChunk;
            return this;
        }

        public Builder withExitSpecificStoreBacks(boolean exitSpecificStoreBacks) {
            this.exitSpecificStoreBacks = exitSpecificStoreBacks;
            return this;
        }

        public Builder withPerEntryLoads(boolean perEntryLoads) {
            this.perEntryLoads = perEntryLoads;
            return this;
        }

        public Builder withMaxChainedEntries(int maxChainedEntries) {
            if (maxChainedEntries < 0 || maxChainedEntries > 64) {
                throw new IllegalArgumentException(
                        "maxChainedEntries must be in 0..64: " + maxChainedEntries);
            }
            this.maxChainedEntries = maxChainedEntries;
            return this;
        }

        public Builder withSparseSwitchLowering(boolean sparseSwitchLowering) {
            this.sparseSwitchLowering = sparseSwitchLowering;
            return this;
        }

        public Builder withDispatchHubThreading(boolean dispatchHubThreading) {
            this.dispatchHubThreading = dispatchHubThreading;
            return this;
        }

        public Builder withColdDmlSplitting(boolean coldDmlSplitting) {
            this.coldDmlSplitting = coldDmlSplitting;
            return this;
        }

        public Builder withExecutionProfile(ExecutionProfile executionProfile) {
            this.executionProfile = executionProfile;
            return this;
        }

        public MethodSplittingOptions build() {
            return new MethodSplittingOptions(
                    enabled,
                    hugeMethodLimit,
                    coldChunkLimit,
                    inlineLimit,
                    inlineHeat,
                    maxMemorySites,
                    residentHotChunk,
                    exitSpecificStoreBacks,
                    perEntryLoads,
                    maxChainedEntries,
                    sparseSwitchLowering,
                    dispatchHubThreading,
                    coldDmlSplitting,
                    executionProfile);
        }
    }
}
