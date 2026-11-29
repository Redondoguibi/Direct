package com.redondoguibi.direct.optimization;

import com.redondoguibi.direct.optimization.mixin.ViewAreaAccessor;

import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LevelHeightAccessor;

/** Section lookup through vanilla's view area, as {@code LevelRenderer.isSectionCompiled} does it. Render thread only. */
public final class ViewAreaSections implements EntitySectionCulling.Sections {
    private final ViewArea area;
    private final LevelHeightAccessor heights;
    private final BlockPos.MutableBlockPos lookup = new BlockPos.MutableBlockPos();

    public ViewAreaSections(ViewArea area) {
        this.area = area;
        this.heights = area.getLevelHeightAccessor();
    }

    @Override
    public SectionVisibilityStamp direct$sectionAt(int sectionX, int sectionY, int sectionZ) {
        return sectionAt(this.area, this.lookup, sectionX, sectionY, sectionZ);
    }

    /** {@code null} when the view area has no slot for the section, or the slot holds another section. */
    public static SectionVisibilityStamp sectionAt(ViewArea area, BlockPos.MutableBlockPos lookup,
                                                   int sectionX, int sectionY, int sectionZ) {
        SectionRenderDispatcher.RenderSection section = ((ViewAreaAccessor) area)
                .direct$renderSectionAt(lookup.set(sectionX << 4, sectionY << 4, sectionZ << 4));
        if (section == null) return null;
        BlockPos origin = section.getOrigin();
        // The view area wraps coordinates; a slot holding another section says nothing about this one.
        if (origin.getX() >> 4 != sectionX || origin.getY() >> 4 != sectionY || origin.getZ() >> 4 != sectionZ) return null;
        return (SectionVisibilityStamp) section;
    }

    @Override
    public int direct$minBuildHeight() {
        return this.heights.getMinBuildHeight();
    }

    @Override
    public int direct$maxBuildHeight() {
        return this.heights.getMaxBuildHeight();
    }
}
