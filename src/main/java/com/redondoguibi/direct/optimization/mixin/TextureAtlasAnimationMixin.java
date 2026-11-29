package com.redondoguibi.direct.optimization.mixin;

import java.util.Map;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.redondoguibi.direct.optimization.AnimationTracking;
import com.redondoguibi.direct.optimization.SectionVisibility;
import com.redondoguibi.direct.optimization.ViewAreaSections;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.InventoryMenu;

/** Block atlas lifecycle for AnimationTracking: index on upload, visibility pass before each animation tick. */
@Mixin(TextureAtlas.class)
abstract class TextureAtlasAnimationMixin {
    @Shadow private Map<ResourceLocation, TextureAtlasSprite> texturesByName;

    @Shadow
    public abstract ResourceLocation location();

    @Inject(method = "upload(Lnet/minecraft/client/renderer/texture/SpriteLoader$Preparations;)V", at = @At("RETURN"))
    private void direct$indexAnimatedSprites(SpriteLoader.Preparations preparations, CallbackInfo callback) {
        if (InventoryMenu.BLOCK_ATLAS.equals(this.location())) {
            AnimationTracking.rebuild(((TextureAtlas) (Object) this).getId(), this.texturesByName.values());
        }
    }

    @Inject(method = "clearTextureData()V", at = @At("HEAD"))
    private void direct$forgetAnimatedSprites(CallbackInfo callback) {
        if (InventoryMenu.BLOCK_ATLAS.equals(this.location())) AnimationTracking.clear();
    }

    @Inject(method = "cycleAnimationFrames()V", at = @At("HEAD"))
    private void direct$markVisibleSprites(CallbackInfo callback) {
        if (!InventoryMenu.BLOCK_ATLAS.equals(this.location())) return;
        var levelRenderer = Minecraft.getInstance().levelRenderer;
        if (levelRenderer == null) {
            AnimationTracking.onBlockAtlasTick(null, null);
            return;
        }
        var sections = (LevelRendererSectionsAccessor) levelRenderer;
        var area = sections.direct$viewArea();
        AnimationTracking.onBlockAtlasTick(SectionVisibility.stamps(sections.direct$visibleSections()),
                area == null ? null : new ViewAreaSections(area));
    }
}
