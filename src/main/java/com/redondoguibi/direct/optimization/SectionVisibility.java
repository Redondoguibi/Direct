package com.redondoguibi.direct.optimization;

import java.util.List;

/**
 * Generation counter behind {@link SectionVisibilityStamp}: each user starts a generation, and the
 * first query of that generation writes it into every section of {@code LevelRenderer.visibleSections}.
 * A section is visible in the generation when its stamp equals it. Render thread only.
 */
public final class SectionVisibility {
    private static int generation;
    private static int stampedGeneration = -1;

    private SectionVisibility() {}

    /** Starts a new generation; nothing is stamped until {@link #stampIfNeeded} runs. */
    public static int beginGeneration() {
        return ++generation;
    }

    public static int generation() {
        return generation;
    }

    /** Stamps the list once per generation (a field write per section). */
    public static void stampIfNeeded(List<? extends SectionVisibilityStamp> visibleSections) {
        if (stampedGeneration == generation) return;
        stampedGeneration = generation;
        int current = generation;
        for (int i = 0, size = visibleSections.size(); i < size; i++) visibleSections.get(i).direct$setVisibleFrame(current);
    }

    /** Lets {@code LevelRenderer.visibleSections} (a list of RenderSection) be stamped through the interface. */
    @SuppressWarnings("unchecked")
    public static List<? extends SectionVisibilityStamp> stamps(List<?> renderSections) {
        return (List<? extends SectionVisibilityStamp>) renderSections;
    }
}
