package com.redondoguibi.direct.optimization.mixin;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.redondoguibi.direct.optimization.EntitySectionCulling;
import com.redondoguibi.direct.optimization.SectionVisibility;
import com.redondoguibi.direct.optimization.SectionVisibilityStamp;
import com.redondoguibi.direct.optimization.ViewAreaSections;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;

/**
 * Sodium entity culling for the main camera pass only: the wrapped call is the single
 * {@code shouldRender} test of {@code renderLevel}'s entity loop, so shadow passes, other cameras
 * and mods calling the dispatcher directly keep vanilla's frustum-only rule.
 */
@Mixin(LevelRenderer.class)
abstract class LevelRendererEntityCullingMixin implements EntitySectionCulling.Sections {
    @Shadow @Final private ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections;
    @Shadow private ViewArea viewArea;
    @Shadow private ClientLevel level;
    @Shadow @Final private Minecraft minecraft;
    @Shadow @Final private EntityRenderDispatcher entityRenderDispatcher;

    @Unique
    private final BlockPos.MutableBlockPos direct$lookup = new BlockPos.MutableBlockPos();

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void direct$beginEntityCullingFrame(CallbackInfo callback) {
        EntitySectionCulling.beginFrame();
    }

    @WrapOperation(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;shouldRender(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDD)Z"))
    private boolean direct$cullHiddenEntity(EntityRenderDispatcher dispatcher, Entity entity, Frustum frustum,
            double camX, double camY, double camZ, Operation<Boolean> original) {
        if (!original.call(dispatcher, entity, frustum, camX, camY, camZ)) return false;
        if (this.viewArea == null || this.level == null) return true;
        if (EntitySectionCulling.alwaysVisible(entity, dispatcher.getRenderer(entity),
                this.minecraft.shouldEntityAppearGlowing(entity),
                this.minecraft.player != null && entity.hasCustomOutlineRendering(this.minecraft.player))) return true;
        EntitySectionCulling.stampIfNeeded(SectionVisibility.stamps(this.visibleSections));
        return EntitySectionCulling.anySectionVisible(entity.getBoundingBoxForCulling(), this);
    }

    @Override
    public SectionVisibilityStamp direct$sectionAt(int sectionX, int sectionY, int sectionZ) {
        ViewArea area = this.viewArea;
        return area == null ? null : ViewAreaSections.sectionAt(area, this.direct$lookup, sectionX, sectionY, sectionZ);
    }

    @Override
    public int direct$minBuildHeight() {
        return this.level.getMinBuildHeight();
    }

    @Override
    public int direct$maxBuildHeight() {
        return this.level.getMaxBuildHeight();
    }
}
