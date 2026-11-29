package com.redondoguibi.direct.compat;

import java.util.List;
import java.util.Set;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import com.redondoguibi.direct.backend.Dx12Mode;

/**
 * Flywheel compatibility mixins: only while the DX12-only backend runs and Flywheel is installed. Dx12Mode has already
 * checked that the installed Flywheel declares the hooked method (otherwise the DX12-only mode stays off), so the
 * apply is logged to make a missing one visible instead of silent.
 */
public final class DirectFlywheelMixinPlugin implements IMixinConfigPlugin {
    @Override public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return Dx12Mode.active() && Dx12Mode.flywheelLoaded();
    }

    @Override public void postApply(String name, ClassNode node, String mixin, IMixinInfo info) {
        org.slf4j.LoggerFactory.getLogger("Direct backend").info("Flywheel switched to its 'off' backend ({} applied to {})",
                mixin.substring(mixin.lastIndexOf('.') + 1), name);
    }

    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String name, ClassNode node, String mixin, IMixinInfo info) {}
}
