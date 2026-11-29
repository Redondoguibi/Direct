package com.redondoguibi.direct.optimization;

/**
 * Added to vanilla's {@code SectionRenderDispatcher.RenderSection}: the frame in which the section
 * was last found in {@code LevelRenderer.visibleSections}. Written and read on the render thread.
 */
public interface SectionVisibilityStamp {
    int direct$visibleFrame();

    void direct$setVisibleFrame(int frame);
}
