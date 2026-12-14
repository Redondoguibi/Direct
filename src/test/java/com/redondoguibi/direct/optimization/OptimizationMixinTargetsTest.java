package com.redondoguibi.direct.optimization;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

/**
 * Mixins are not applied in unit tests, so their targets are checked against the real Minecraft
 * 1.21.1 / NeoForge 21.1 bytecode on the test classpath instead: every method, field and invoked
 * instruction named by an optimization mixin must exist with the exact descriptor and owner. A
 * renamed or patched target fails here instead of silently skipping the optimization in game.
 */
class OptimizationMixinTargetsTest {
    private static ClassNode load(String internalName) throws IOException {
        try (InputStream stream = OptimizationMixinTargetsTest.class.getClassLoader().getResourceAsStream(internalName + ".class")) {
            assertNotNull(stream, "target class missing from the classpath: " + internalName);
            ClassNode node = new ClassNode();
            new ClassReader(stream).accept(node, 0);
            return node;
        }
    }

    private static MethodNode method(ClassNode owner, String name, String descriptor) {
        return owner.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals(descriptor)).findFirst()
                .orElseThrow(() -> new AssertionError(owner.name + "." + name + descriptor + " not found; same name: "
                        + owner.methods.stream().filter(m -> m.name.equals(name)).map(m -> m.desc).toList()));
    }

    private static void field(ClassNode owner, String name, String descriptor, boolean expectFinal) {
        var field = owner.fields.stream().filter(f -> f.name.equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError(owner.name + "." + name + " not found"));
        assertEquals(descriptor, field.desc, owner.name + "." + name);
        assertEquals(expectFinal, (field.access & Opcodes.ACC_FINAL) != 0, owner.name + "." + name + " finality (@Final/@Mutable)");
    }

    private static long invocations(MethodNode method, int opcode, String owner, String name, String descriptor) {
        long count = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call && call.getOpcode() == opcode
                    && call.owner.equals(owner) && call.name.equals(name) && call.desc.equals(descriptor)) count++;
        }
        return count;
    }

    @Test
    void biomeTemperature() throws IOException {
        ClassNode biome = load("net/minecraft/world/level/biome/Biome");
        method(biome, "getTemperature", "(Lnet/minecraft/core/BlockPos;)F");
        method(biome, "getHeightAdjustedTemperature", "(Lnet/minecraft/core/BlockPos;)F");
    }

    @Test
    void classInstanceMultiMap() throws IOException {
        ClassNode map = load("net/minecraft/util/ClassInstanceMultiMap");
        method(map, "<init>", "(Ljava/lang/Class;)V");
        method(map, "find", "(Ljava/lang/Class;)Ljava/util/Collection;");
        field(map, "byClass", "Ljava/util/Map;", true);
    }

    @Test
    void trackedEntity() throws IOException {
        ClassNode tracked = load("net/minecraft/server/level/ChunkMap$TrackedEntity");
        assertTrue(tracked.methods.stream().anyMatch(m -> m.name.equals("<init>")));
        field(tracked, "seenBy", "Ljava/util/Set;", true);
    }

    @Test
    void threadPriorities() throws IOException {
        MethodNode makeExecutor = method(load("net/minecraft/Util"), "makeExecutor", "(Ljava/lang/String;)Ljava/util/concurrent/ExecutorService;");
        assertEquals(1, invocations(makeExecutor, Opcodes.INVOKESPECIAL, "java/util/concurrent/ForkJoinPool", "<init>",
                "(ILjava/util/concurrent/ForkJoinPool$ForkJoinWorkerThreadFactory;Ljava/lang/Thread$UncaughtExceptionHandler;Z)V"));
        assertTrue(load("net/minecraft/client/server/IntegratedServer").methods.stream().anyMatch(m -> m.name.equals("<init>")));
        method(load("net/minecraft/server/MinecraftServer"), "getRunningThread", "()Ljava/lang/Thread;");
    }

    @Test
    void blockStateCacheArrays() throws IOException {
        ClassNode cache = load("net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase$Cache");
        MethodNode constructor = cache.methods.stream().filter(m -> m.name.equals("<init>")).findFirst().orElseThrow();
        assertTrue(invocations(constructor, Opcodes.INVOKESTATIC, "net/minecraft/world/level/block/SupportType", "values",
                "()[Lnet/minecraft/world/level/block/SupportType;") >= 1);
        assertEquals(1, invocations(constructor, Opcodes.INVOKESTATIC, "net/minecraft/core/Direction$Axis", "values",
                "()[Lnet/minecraft/core/Direction$Axis;"));
    }

    @Test
    void stateHolderNeighbours() throws IOException {
        ClassNode holder = load("net/minecraft/world/level/block/state/StateHolder");
        method(holder, "populateNeighbours", "(Ljava/util/Map;)V");
        field(holder, "neighbours", "Lcom/google/common/collect/Table;", false);
    }

    @Test
    void multipartDeduplication() throws IOException {
        method(load("net/minecraft/client/renderer/block/model/multipart/Selector"), "getPredicate",
                "(Lnet/minecraft/world/level/block/state/StateDefinition;)Ljava/util/function/Predicate;");
        MethodNode build = method(load("net/minecraft/client/resources/model/MultiPartBakedModel$Builder"), "build",
                "()Lnet/minecraft/client/resources/model/BakedModel;");
        boolean news = false;
        for (AbstractInsnNode instruction : build.instructions)
            news |= instruction instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW
                    && type.desc.equals("net/minecraft/client/resources/model/MultiPartBakedModel");
        assertTrue(news, "Builder.build must construct MultiPartBakedModel directly");
        assertEquals(1, invocations(build, Opcodes.INVOKESPECIAL, "net/minecraft/client/resources/model/MultiPartBakedModel", "<init>", "(Ljava/util/List;)V"));
        ClassNode model = load("net/minecraft/client/resources/model/MultiPartBakedModel");
        method(model, "getSelectors", "(Lnet/minecraft/world/level/block/state/BlockState;)Ljava/util/BitSet;");
        field(model, "selectors", "Ljava/util/List;", true);
        method(load("net/minecraft/client/resources/model/ModelBakery"), "bakeModels",
                "(Lnet/minecraft/client/resources/model/ModelBakery$TextureGetter;)V");
    }

    private static final String RENDER_LEVEL = "(Lnet/minecraft/client/DeltaTracker;ZLnet/minecraft/client/Camera;"
            + "Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;"
            + "Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;)V";

    @Test
    void entitySectionCulling() throws IOException {
        ClassNode levelRenderer = load("net/minecraft/client/renderer/LevelRenderer");
        MethodNode renderLevel = method(levelRenderer, "renderLevel", RENDER_LEVEL);
        // Exactly one call: the entity loop's test. The wrapper relies on not touching any other caller.
        assertEquals(1, invocations(renderLevel, Opcodes.INVOKEVIRTUAL, "net/minecraft/client/renderer/entity/EntityRenderDispatcher",
                "shouldRender", "(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDD)Z"));
        field(levelRenderer, "visibleSections", "Lit/unimi/dsi/fastutil/objects/ObjectArrayList;", true);
        field(levelRenderer, "viewArea", "Lnet/minecraft/client/renderer/ViewArea;", false);
        field(levelRenderer, "level", "Lnet/minecraft/client/multiplayer/ClientLevel;", false);
        field(levelRenderer, "minecraft", "Lnet/minecraft/client/Minecraft;", true);
        field(levelRenderer, "entityRenderDispatcher", "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;", true);
        method(load("net/minecraft/client/renderer/ViewArea"), "getRenderSectionAt",
                "(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection;");
        method(load("net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection"), "getOrigin",
                "()Lnet/minecraft/core/BlockPos;");
        // The renderer classes treated as plain must keep the descriptor the override scan looks for.
        method(load("net/minecraft/client/renderer/entity/EntityRenderer"), "shouldRender",
                "(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDD)Z");
        method(load("net/minecraft/client/Minecraft"), "shouldEntityAppearGlowing", "(Lnet/minecraft/world/entity/Entity;)Z");
    }

    @Test
    void solidNeighbourFaces() throws IOException {
        MethodNode shouldRenderFace = method(load("net/minecraft/world/level/block/Block"), "shouldRenderFace",
                "(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/BlockGetter;"
                        + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;Lnet/minecraft/core/BlockPos;)Z");
        long pairKeys = 0;
        for (AbstractInsnNode instruction : shouldRenderFace.instructions)
            if (instruction instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW
                    && type.desc.equals("net/minecraft/world/level/block/Block$BlockStatePairKey")) pairKeys++;
        assertEquals(1, pairKeys, "one occlusion cache key per call");
        // The skipRendering / hidesNeighborFace / canOcclude checks must precede the key (the shortcut
        // only answers inside the canOcclude branch).
        int canOcclude = -1, key = -1, index = 0;
        for (AbstractInsnNode instruction : shouldRenderFace.instructions) {
            if (instruction instanceof MethodInsnNode call && call.name.equals("canOcclude") && canOcclude < 0) canOcclude = index;
            if (instruction instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW && key < 0) key = index;
            index++;
        }
        assertTrue(canOcclude >= 0 && canOcclude < key);
        // Exactly two BlockState locals in scope: the parameter (ordinal 0) and the neighbour (ordinal 1).
        long stateLocals = shouldRenderFace.localVariables.stream()
                .filter(local -> local.desc.equals("Lnet/minecraft/world/level/block/state/BlockState;")).count();
        assertEquals(2, stateLocals);
        ClassNode stateBase = load("net/minecraft/world/level/block/state/BlockBehaviour$BlockStateBase");
        method(stateBase, "isSolidRender", "(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;)Z");
        method(stateBase, "getFaceOcclusionShape",
                "(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;)Lnet/minecraft/world/phys/shapes/VoxelShape;");
    }

    @Test
    void flatGuiItems() throws IOException {
        ClassNode itemRenderer = load("net/minecraft/client/renderer/entity/ItemRenderer");
        MethodNode render = method(itemRenderer, "render", "(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;"
                + "ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V");
        assertEquals(1, invocations(render, Opcodes.INVOKEVIRTUAL, "net/minecraft/client/renderer/entity/ItemRenderer", "renderModelLists",
                "(Lnet/minecraft/client/resources/model/BakedModel;Lnet/minecraft/world/item/ItemStack;IILcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;)V"));
        MethodNode quadList = method(itemRenderer, "renderQuadList", "(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;"
                + "Ljava/util/List;Lnet/minecraft/world/item/ItemStack;II)V");
        assertTrue((quadList.access & Opcodes.ACC_PUBLIC) != 0, "renderQuadList is called from the wrapper");
        // Vanilla's renderModelLists order: the six directions, then the unculled list.
        MethodNode modelLists = method(itemRenderer, "renderModelLists",
                "(Lnet/minecraft/client/resources/model/BakedModel;Lnet/minecraft/world/item/ItemStack;IILcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;)V");
        assertEquals(2, invocations(modelLists, Opcodes.INVOKEINTERFACE, "net/minecraft/client/resources/model/BakedModel", "getQuads",
                "(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/Direction;Lnet/minecraft/util/RandomSource;)Ljava/util/List;"));
        method(load("net/minecraft/client/renderer/GameRenderer"), "renderLevel", "(Lnet/minecraft/client/DeltaTracker;)V");
        field(load("net/minecraft/client/renderer/block/model/ItemTransforms"), "gui", "Lnet/minecraft/client/renderer/block/model/ItemTransform;", true);
        field(load("net/minecraft/client/renderer/block/model/ItemTransform"), "NO_TRANSFORM", "Lnet/minecraft/client/renderer/block/model/ItemTransform;", true);
    }

    @Test
    void animateVisibleTextures() throws IOException {
        ClassNode ticker = load("net/minecraft/client/renderer/texture/SpriteContents$Ticker");
        method(ticker, "<init>", "(Lnet/minecraft/client/renderer/texture/SpriteContents;"
                + "Lnet/minecraft/client/renderer/texture/SpriteContents$AnimatedTexture;"
                + "Lnet/minecraft/client/renderer/texture/SpriteContents$InterpolationData;)V");
        MethodNode tick = method(ticker, "tickAndUpload", "(II)V");
        field(ticker, "frame", "I", false);
        field(ticker, "subFrame", "I", false);
        // The skipped path replicates exactly this counter update; uploads go through uploadFrame or interpolation.
        assertEquals(1, invocations(tick, Opcodes.INVOKEVIRTUAL, "net/minecraft/client/renderer/texture/SpriteContents$AnimatedTexture",
                "uploadFrame", "(III)V"));
        ClassNode animated = load("net/minecraft/client/renderer/texture/SpriteContents$AnimatedTexture");
        field(animated, "frames", "Ljava/util/List;", true);
        method(animated, "uploadFrame", "(III)V");
        MethodNode createTicker = method(animated, "createTicker", "()Lnet/minecraft/client/renderer/texture/SpriteTicker;");
        assertEquals(1, invocations(createTicker, Opcodes.INVOKESPECIAL, "net/minecraft/client/renderer/texture/SpriteContents$Ticker", "<init>",
                "(Lnet/minecraft/client/renderer/texture/SpriteContents;Lnet/minecraft/client/renderer/texture/SpriteContents$AnimatedTexture;"
                        + "Lnet/minecraft/client/renderer/texture/SpriteContents$InterpolationData;)V"));
        ClassNode frameInfo = load("net/minecraft/client/renderer/texture/SpriteContents$FrameInfo");
        field(frameInfo, "index", "I", true);
        field(frameInfo, "time", "I", true);
        ClassNode atlas = load("net/minecraft/client/renderer/texture/TextureAtlas");
        field(atlas, "texturesByName", "Ljava/util/Map;", false);
        method(atlas, "upload", "(Lnet/minecraft/client/renderer/texture/SpriteLoader$Preparations;)V");
        method(atlas, "clearTextureData", "()V");
        method(atlas, "cycleAnimationFrames", "()V");
        method(atlas, "location", "()Lnet/minecraft/resources/ResourceLocation;");
        method(load("com/mojang/blaze3d/vertex/BufferUploader"), "upload",
                "(Lcom/mojang/blaze3d/vertex/MeshData;)Lcom/mojang/blaze3d/vertex/VertexBuffer;");
        method(load("net/minecraft/client/renderer/GameRenderer"), "render", "(Lnet/minecraft/client/DeltaTracker;Z)V");
        method(load("net/minecraft/client/renderer/chunk/SectionCompiler"), "compile",
                "(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderChunkRegion;"
                        + "Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;"
                        + "Ljava/util/List;)Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;");
        field(load("net/minecraft/client/renderer/chunk/SectionCompiler$Results"), "renderedLayers", "Ljava/util/Map;", true);
        field(load("net/minecraft/client/renderer/LevelRenderer"), "visibleSections", "Lit/unimi/dsi/fastutil/objects/ObjectArrayList;", true);
    }

    @Test
    void graphAngleCulling() throws IOException {
        MethodNode runUpdates = method(load("net/minecraft/client/renderer/SectionOcclusionGraph"), "runUpdates",
                "(Lnet/minecraft/client/renderer/SectionOcclusionGraph$GraphStorage;Lnet/minecraft/world/phys/Vec3;"
                        + "Ljava/util/Queue;ZLjava/util/function/Consumer;)V");
        assertEquals(1, invocations(runUpdates, Opcodes.INVOKEVIRTUAL, "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$CompiledSection",
                "facesCanSeeEachother", "(Lnet/minecraft/core/Direction;Lnet/minecraft/core/Direction;)Z"));
        // @Local(ordinal = 0) RenderSection must be the node's own section, declared before the neighbour.
        var sections = runUpdates.localVariables.stream()
                .filter(local -> local.desc.equals("Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection;"))
                .sorted(java.util.Comparator.comparingInt(local -> local.index)).toList();
        assertTrue(sections.size() >= 2);
        int call = -1, index = 0;
        for (AbstractInsnNode instruction : runUpdates.instructions) {
            if (instruction instanceof MethodInsnNode m && m.name.equals("facesCanSeeEachother")) call = index;
            index++;
        }
        int own = runUpdates.instructions.indexOf(sections.get(0).start);
        assertTrue(own < call, "the node section is in scope at the connectivity test");
        long vec3Args = runUpdates.localVariables.stream().filter(l -> l.desc.equals("Lnet/minecraft/world/phys/Vec3;")
                && l.index <= 5).count();
        assertEquals(1, vec3Args, "a single Vec3 parameter: the camera position");
    }

    @Test
    void modelPartLookups() throws IOException {
        method(load("net/minecraft/client/model/HierarchicalModel"), "getAnyDescendantWithName", "(Ljava/lang/String;)Ljava/util/Optional;");
        method(load("net/minecraft/client/model/HierarchicalModel"), "root", "()Lnet/minecraft/client/model/geom/ModelPart;");
        ClassNode part = load("net/minecraft/client/model/geom/ModelPart");
        method(part, "getAllParts", "()Ljava/util/stream/Stream;");
        field(part, "children", "Ljava/util/Map;", true);
    }

    @Test
    void glTerrain() throws IOException {
        ClassNode levelRenderer = load("net/minecraft/client/renderer/LevelRenderer");
        MethodNode layer = method(levelRenderer, "renderSectionLayer",
                "(Lnet/minecraft/client/renderer/RenderType;DDDLorg/joml/Matrix4f;Lorg/joml/Matrix4f;)V");
        method(levelRenderer, "renderLevel", RENDER_LEVEL);
        field(levelRenderer, "visibleSections", "Lit/unimi/dsi/fastutil/objects/ObjectArrayList;", true);
        // The skip hook: one emptiness test per section in the draw loop, with one RenderSection local in scope there.
        assertEquals(1, invocations(layer, Opcodes.INVOKEVIRTUAL, "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$CompiledSection",
                "isEmpty", "(Lnet/minecraft/client/renderer/RenderType;)Z"));
        // The layer ends with this public notification, which the fully replaced path sends itself.
        assertEquals(1, invocations(layer, Opcodes.INVOKESTATIC, "net/neoforged/neoforge/client/ClientHooks", "dispatchRenderStage",
                "(Lnet/minecraft/client/renderer/RenderType;Lnet/minecraft/client/renderer/LevelRenderer;Lorg/joml/Matrix4f;"
                        + "Lorg/joml/Matrix4f;ILnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/culling/Frustum;)V"));
        method(levelRenderer, "countRenderedSections", "()I");
        method(levelRenderer, "allChanged", "()V");
        ClassNode vertexBuffer = load("com/mojang/blaze3d/vertex/VertexBuffer");
        method(vertexBuffer, "upload", "(Lcom/mojang/blaze3d/vertex/MeshData;)V");
        method(vertexBuffer, "close", "()V");
        method(vertexBuffer, "unbind", "()V");
        method(load("com/mojang/blaze3d/vertex/MeshData"), "close", "()V");
        method(load("net/minecraft/client/renderer/chunk/SectionCompiler"), "compile",
                "(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderChunkRegion;"
                        + "Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;"
                        + "Ljava/util/List;)Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;");
        // Section layers reach the GPU through exactly this upload, on the render thread.
        ClassNode dispatcher = load("net/minecraft/client/renderer/chunk/SectionRenderDispatcher");
        MethodNode upload = dispatcher.methods.stream().filter(m -> m.name.startsWith("lambda$uploadSectionLayer")).findFirst()
                .orElseThrow(() -> new AssertionError("uploadSectionLayer lambda"));
        assertEquals(1, invocations(upload, Opcodes.INVOKEVIRTUAL, "com/mojang/blaze3d/vertex/VertexBuffer", "upload",
                "(Lcom/mojang/blaze3d/vertex/MeshData;)V"));
        method(load("net/minecraft/client/renderer/ShaderInstance"), "clear", "()V");
        ClassNode compiled = load("net/minecraft/client/renderer/chunk/SectionRenderDispatcher$CompiledSection");
        field(compiled, "hasBlocks", "Ljava/util/Set;", true);
        method(compiled, "hasNoRenderableLayers", "()Z");
        ClassNode section = load("net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection");
        field(section, "buffers", "Ljava/util/Map;", true);
        method(section, "getBuffer", "(Lnet/minecraft/client/renderer/RenderType;)Lcom/mojang/blaze3d/vertex/VertexBuffer;");
        // The layer set is filled before the section is published (setCompiled) and only read afterwards.
        ClassNode rebuild = load("net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection$RebuildTask");
        long adds = rebuild.methods.stream().mapToLong(m -> invocations(m, Opcodes.INVOKEINTERFACE, "java/util/Set", "add",
                "(Ljava/lang/Object;)Z")).sum();
        assertEquals(1, adds, "one hasBlocks.add, in the rebuild before setCompiled");
        method(load("net/minecraft/client/renderer/GameRenderer"), "getRendertypeSolidShader", "()Lnet/minecraft/client/renderer/ShaderInstance;");
    }

    @Test
    void clientBiomeLookups() throws IOException {
        ClassNode level = load("net/minecraft/client/multiplayer/ClientLevel");
        String getBiome = "(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/core/Holder;";
        MethodNode animate = method(level, "doAnimateTick",
                "(IIIILnet/minecraft/util/RandomSource;Lnet/minecraft/world/level/block/Block;Lnet/minecraft/core/BlockPos$MutableBlockPos;)V");
        assertEquals(1, invocations(animate, Opcodes.INVOKEVIRTUAL, "net/minecraft/client/multiplayer/ClientLevel", "getBiome", getBiome));
        // The looked-up biome is only asked for its ambient particle: getBiome -> Holder.value -> getAmbientParticle.
        java.util.List<String> calls = new java.util.ArrayList<>();
        for (AbstractInsnNode instruction : animate.instructions)
            if (instruction instanceof MethodInsnNode call) calls.add(call.owner + "." + call.name);
        int at = calls.indexOf("net/minecraft/client/multiplayer/ClientLevel.getBiome");
        assertEquals(java.util.List.of("net/minecraft/core/Holder.value", "net/minecraft/world/level/biome/Biome.getAmbientParticle"),
                calls.subList(at + 1, at + 3));
        method(level, "getUncachedNoiseBiome", "(III)Lnet/minecraft/core/Holder;");
        MethodNode tint = method(level, "calculateBlockTint",
                "(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/ColorResolver;)I");
        assertEquals(2, invocations(tint, Opcodes.INVOKEVIRTUAL, "net/minecraft/client/multiplayer/ClientLevel", "getBiome", getBiome));
        ClassNode manager = load("net/minecraft/world/level/biome/BiomeManager");
        method(manager, "getNoiseBiomeAtQuart", "(III)Lnet/minecraft/core/Holder;");
        field(manager, "noiseBiomeSource", "Lnet/minecraft/world/level/biome/BiomeManager$NoiseBiomeSource;", true);
        // Sky and fog colour reach the cache through getNoiseBiomeAtQuart.
        long skyLambdas = level.methods.stream().filter(m -> m.name.startsWith("lambda$getSkyColor")).mapToLong(m -> invocations(m,
                Opcodes.INVOKEVIRTUAL, "net/minecraft/world/level/biome/BiomeManager", "getNoiseBiomeAtQuart", "(III)Lnet/minecraft/core/Holder;")).sum();
        assertEquals(1, skyLambdas);
        ClassNode fog = load("net/minecraft/client/renderer/FogRenderer");
        long fogLambdas = fog.methods.stream().mapToLong(m -> invocations(m, Opcodes.INVOKEVIRTUAL,
                "net/minecraft/world/level/biome/BiomeManager", "getNoiseBiomeAtQuart", "(III)Lnet/minecraft/core/Holder;")).sum();
        assertEquals(1, fogLambdas);
        ClassNode storage = load("net/minecraft/client/multiplayer/ClientChunkCache$Storage");
        method(storage, "replace", "(ILnet/minecraft/world/level/chunk/LevelChunk;)V");
        method(storage, "replace", "(ILnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/world/level/chunk/LevelChunk;)Lnet/minecraft/world/level/chunk/LevelChunk;");
        ClassNode chunk = load("net/minecraft/world/level/chunk/LevelChunk");
        assertTrue(chunk.methods.stream().anyMatch(m -> m.name.equals("replaceWithPacketData")));
        method(chunk, "replaceBiomes", "(Lnet/minecraft/network/FriendlyByteBuf;)V");
        // Every write of a client chunk storage slot goes through replace (the field is only read elsewhere).
        ClassNode cache = load("net/minecraft/client/multiplayer/ClientChunkCache");
        for (MethodNode m : cache.methods) {
            assertEquals(0, invocations(m, Opcodes.INVOKEVIRTUAL, "java/util/concurrent/atomic/AtomicReferenceArray", "set",
                    "(ILjava/lang/Object;)V"), "ClientChunkCache." + m.name + " writes the storage directly");
        }
        ClassNode section = load("net/minecraft/world/level/chunk/LevelChunkSection");
        field(section, "biomes", "Lnet/minecraft/world/level/chunk/PalettedContainerRO;", false);
        method(load("net/minecraft/world/level/chunk/PalettedContainerRO"), "maybeHas", "(Ljava/util/function/Predicate;)Z");
    }

    private static long stringBeforeCall(MethodNode method, String constant, String owner, String name, String descriptor) {
        long count = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof org.objectweb.asm.tree.LdcInsnNode ldc && constant.equals(ldc.cst)) {
                AbstractInsnNode next = ldc.getNext();
                while (next != null && next.getOpcode() < 0) next = next.getNext();
                if (next instanceof MethodInsnNode call && call.owner.equals(owner) && call.name.equals(name)
                        && call.desc.equals(descriptor)) count++;
            }
        }
        return count;
    }

    @Test
    void fogOcclusion() throws IOException {
        ClassNode levelRenderer = load("net/minecraft/client/renderer/LevelRenderer");
        MethodNode layer = method(levelRenderer, "renderSectionLayer",
                "(Lnet/minecraft/client/renderer/RenderType;DDDLorg/joml/Matrix4f;Lorg/joml/Matrix4f;)V");
        // The skip hook shares the GL terrain's: one emptiness test per section, one RenderSection local in scope.
        assertEquals(1, invocations(layer, Opcodes.INVOKEVIRTUAL, "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$CompiledSection",
                "isEmpty", "(Lnet/minecraft/client/renderer/RenderType;)Z"));
        ClassNode gameRenderer = load("net/minecraft/client/renderer/GameRenderer");
        for (String shader : new String[] {"Solid", "CutoutMipped", "Cutout", "Translucent", "Tripwire"})
            method(gameRenderer, "getRendertype" + shader + "Shader", "()Lnet/minecraft/client/renderer/ShaderInstance;");
        ClassNode renderSystem = load("com/mojang/blaze3d/systems/RenderSystem");
        method(renderSystem, "getShaderFogStart", "()F");
        method(renderSystem, "getShaderFogEnd", "()F");
        method(renderSystem, "getShaderFogColor", "()[F");
        method(renderSystem, "getShaderFogShape", "()Lcom/mojang/blaze3d/shaders/FogShape;");
    }

    @Test
    void batchedEntities() throws IOException {
        ClassNode levelRenderer = load("net/minecraft/client/renderer/LevelRenderer");
        MethodNode renderLevel = method(levelRenderer, "renderLevel", RENDER_LEVEL);
        String profiler = "net/minecraft/util/profiling/ProfilerFiller";
        // The batching windows open after these profiler sections start and close before destroyProgress.
        for (String section : new String[] {"entities", "blockentities", "destroyProgress"})
            assertEquals(1, stringBeforeCall(renderLevel, section, profiler, "popPush", "(Ljava/lang/String;)V"), section);
        method(levelRenderer, "renderEntity", "(Lnet/minecraft/world/entity/Entity;DDDFLcom/mojang/blaze3d/vertex/PoseStack;"
                + "Lnet/minecraft/client/renderer/MultiBufferSource;)V");
        assertEquals(2, invocations(renderLevel, Opcodes.INVOKEVIRTUAL, "net/minecraft/client/renderer/blockentity/BlockEntityRenderDispatcher",
                "render", "(Lnet/minecraft/world/level/block/entity/BlockEntity;FLcom/mojang/blaze3d/vertex/PoseStack;"
                        + "Lnet/minecraft/client/renderer/MultiBufferSource;)V"));
        field(levelRenderer, "renderBuffers", "Lnet/minecraft/client/renderer/RenderBuffers;", true);
        ClassNode source = load("net/minecraft/client/renderer/MultiBufferSource$BufferSource");
        field(source, "fixedBuffers", "Ljava/util/SequencedMap;", true);
        field(source, "lastSharedType", "Lnet/minecraft/client/renderer/RenderType;", false);
        method(source, "getBuffer", "(Lnet/minecraft/client/renderer/RenderType;)Lcom/mojang/blaze3d/vertex/VertexConsumer;");
        method(source, "endBatch", "()V");
        method(source, "endBatch", "(Lnet/minecraft/client/renderer/RenderType;)V");
        method(source, "endLastBatch", "()V");
        // Read by reflection to classify render types.
        field(load("net/minecraft/client/renderer/RenderType$CompositeRenderType"), "state",
                "Lnet/minecraft/client/renderer/RenderType$CompositeState;", true);
        ClassNode state = load("net/minecraft/client/renderer/RenderType$CompositeState");
        field(state, "transparencyState", "Lnet/minecraft/client/renderer/RenderStateShard$TransparencyStateShard;", true);
        field(state, "depthTestState", "Lnet/minecraft/client/renderer/RenderStateShard$DepthTestStateShard;", true);
        field(state, "writeMaskState", "Lnet/minecraft/client/renderer/RenderStateShard$WriteMaskStateShard;", true);
        field(state, "layeringState", "Lnet/minecraft/client/renderer/RenderStateShard$LayeringStateShard;", true);
        field(state, "outputState", "Lnet/minecraft/client/renderer/RenderStateShard$OutputStateShard;", true);
        ClassNode shards = load("net/minecraft/client/renderer/RenderStateShard");
        field(shards, "NO_TRANSPARENCY", "Lnet/minecraft/client/renderer/RenderStateShard$TransparencyStateShard;", true);
        field(shards, "EQUAL_DEPTH_TEST", "Lnet/minecraft/client/renderer/RenderStateShard$DepthTestStateShard;", true);
        field(shards, "LEQUAL_DEPTH_TEST", "Lnet/minecraft/client/renderer/RenderStateShard$DepthTestStateShard;", true);
        field(shards, "COLOR_DEPTH_WRITE", "Lnet/minecraft/client/renderer/RenderStateShard$WriteMaskStateShard;", true);
        field(shards, "NO_LAYERING", "Lnet/minecraft/client/renderer/RenderStateShard$LayeringStateShard;", true);
        field(shards, "MAIN_TARGET", "Lnet/minecraft/client/renderer/RenderStateShard$OutputStateShard;", true);
        field(shards, "ITEM_ENTITY_TARGET", "Lnet/minecraft/client/renderer/RenderStateShard$OutputStateShard;", true);
        ClassNode bytes = load("com/mojang/blaze3d/vertex/ByteBufferBuilder");
        method(bytes, "<init>", "(I)V");
        method(bytes, "discard", "()V");
        method(bytes, "close", "()V");
        // Name tags in vanilla order: who wrote which vertices (accessor), and copies of vertex ranges.
        field(load("com/mojang/blaze3d/vertex/BufferBuilder"), "vertices", "I", false);
        method(bytes, "reserve", "(I)J");
        method(bytes, "build", "()Lcom/mojang/blaze3d/vertex/ByteBufferBuilder$Result;");
        method(load("com/mojang/blaze3d/vertex/MeshData"), "<init>",
                "(Lcom/mojang/blaze3d/vertex/ByteBufferBuilder$Result;Lcom/mojang/blaze3d/vertex/MeshData$DrawState;)V");
        method(load("com/mojang/blaze3d/vertex/MeshData"), "sortQuads",
                "(Lcom/mojang/blaze3d/vertex/ByteBufferBuilder;Lcom/mojang/blaze3d/vertex/VertexSorting;)Lcom/mojang/blaze3d/vertex/MeshData$SortState;");
    }

    @Test
    void batchedDrawState() throws IOException {
        ClassNode shader = load("net/minecraft/client/renderer/ShaderInstance");
        MethodNode apply = method(shader, "apply", "()V");
        // apply() sends every uniform (one loop) and each sampler's unit; clear() binds program 0.
        assertEquals(1, invocations(apply, Opcodes.INVOKEVIRTUAL, "com/mojang/blaze3d/shaders/Uniform", "upload", "()V"));
        assertEquals(1, invocations(apply, Opcodes.INVOKESTATIC, "com/mojang/blaze3d/shaders/Uniform", "uploadInteger", "(II)V"));
        MethodNode clear = method(shader, "clear", "()V");
        assertEquals(1, invocations(clear, Opcodes.INVOKESTATIC, "com/mojang/blaze3d/shaders/ProgramManager", "glUseProgram", "(I)V"));
        field(shader, "samplerNames", "Ljava/util/List;", true);
        // A held program is bound again only when another one was bound: apply() compares with lastProgramId.
        assertTrue(fieldReads(apply, Opcodes.GETSTATIC, "net/minecraft/client/renderer/ShaderInstance", "lastProgramId") > 0);
        ClassNode uniform = load("com/mojang/blaze3d/shaders/Uniform");
        MethodNode upload = method(uniform, "upload", "()V");
        field(uniform, "location", "I", false);
        field(uniform, "count", "I", true);
        field(uniform, "intValues", "Ljava/nio/IntBuffer;", true);
        field(uniform, "floatValues", "Ljava/nio/FloatBuffer;", true);
        // upload() sends whatever the buffers hold: the values compared are the values sent.
        assertTrue(invocations(upload, Opcodes.INVOKESPECIAL, "com/mojang/blaze3d/shaders/Uniform", "uploadAsFloat", "()V")
                + invocations(upload, Opcodes.INVOKEVIRTUAL, "com/mojang/blaze3d/shaders/Uniform", "uploadAsFloat", "()V") == 1);
        ClassNode texture = load("net/minecraft/client/renderer/texture/AbstractTexture");
        MethodNode setFilter = method(texture, "setFilter", "(ZZ)V");
        method(texture, "bind", "()V");
        // setFilter binds the texture and sets its two filters; a skipped call still binds.
        assertEquals(2, invocations(setFilter, Opcodes.INVOKESTATIC, "com/mojang/blaze3d/platform/GlStateManager", "_texParameter", "(III)V"));
        assertEquals(1, invocations(setFilter, Opcodes.INVOKEVIRTUAL, "net/minecraft/client/renderer/texture/AbstractTexture", "bind", "()V"));
    }

    @Test
    void batchedUploads() throws IOException {
        // BatchedUploads replays vanilla's draw with the vertices at a base vertex of a shared buffer: the steps it
        // repeats must be all the steps vanilla takes, in this order (a hook added here would be skipped there).
        String vertexBuffer = "com/mojang/blaze3d/vertex/VertexBuffer", renderSystem = "com/mojang/blaze3d/systems/RenderSystem";
        String shader = "net/minecraft/client/renderer/ShaderInstance", mesh = "Lcom/mojang/blaze3d/vertex/MeshData;";
        String matrices = "Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;L" + shader + ";";
        ClassNode uploader = load("com/mojang/blaze3d/vertex/BufferUploader");
        ClassNode buffer = load(vertexBuffer);
        MethodNode inner = method(buffer, "_drawWithShader", "(" + matrices + ")V");
        MethodNode draw = method(buffer, "draw", "()V");
        java.util.List<String> indices = calls(method(buffer, "uploadIndexBuffer",
                "(Lcom/mojang/blaze3d/vertex/MeshData$DrawState;Ljava/nio/ByteBuffer;)L" + renderSystem + "$AutoStorageIndexBuffer;"));
        assertAll(
                () -> assertEquals(java.util.List.of("net/minecraft/client/renderer/RenderType.setupRenderState()V",
                        "com/mojang/blaze3d/vertex/BufferUploader.drawWithShader(" + mesh + ")V",
                        "net/minecraft/client/renderer/RenderType.clearRenderState()V"),
                        calls(method(load("net/minecraft/client/renderer/RenderType"), "draw", "(" + mesh + ")V")), "RenderType.draw"),
                // On the render thread drawWithShader runs _drawWithShader right away (elsewhere it records a call).
                () -> assertTrue(calls(method(uploader, "drawWithShader", "(" + mesh + ")V"))
                        .contains("com/mojang/blaze3d/vertex/BufferUploader._drawWithShader(" + mesh + ")V"),
                        () -> "BufferUploader.drawWithShader " + calls(method(uploader, "drawWithShader", "(" + mesh + ")V"))),
                () -> assertEquals(java.util.List.of("com/mojang/blaze3d/vertex/BufferUploader.upload(" + mesh + ")L" + vertexBuffer + ";",
                        renderSystem + ".getModelViewMatrix()Lorg/joml/Matrix4f;", renderSystem + ".getProjectionMatrix()Lorg/joml/Matrix4f;",
                        renderSystem + ".getShader()L" + shader + ";", vertexBuffer + ".drawWithShader(" + matrices + ")V"),
                        calls(method(uploader, "_drawWithShader", "(" + mesh + ")V")), "BufferUploader._drawWithShader"),
                () -> assertTrue(calls(method(buffer, "drawWithShader", "(" + matrices + ")V"))
                        .contains(vertexBuffer + "._drawWithShader(" + matrices + ")V"),
                        () -> "VertexBuffer.drawWithShader " + calls(method(buffer, "drawWithShader", "(" + matrices + ")V"))),
                () -> assertEquals(java.util.List.of("net/minecraft/client/Minecraft.getInstance()Lnet/minecraft/client/Minecraft;",
                        "net/minecraft/client/Minecraft.getWindow()Lcom/mojang/blaze3d/platform/Window;",
                        shader + ".setDefaultUniforms(Lcom/mojang/blaze3d/vertex/VertexFormat$Mode;Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;"
                                + "Lcom/mojang/blaze3d/platform/Window;)V",
                        shader + ".apply()V", vertexBuffer + ".draw()V", shader + ".clear()V"), calls(inner), "VertexBuffer._drawWithShader"),
                () -> assertEquals(1, fieldReads(inner, Opcodes.GETFIELD, vertexBuffer, "mode"), "_drawWithShader reads mode"),
                // draw(): glDrawElements(mode.asGLMode, indexCount, index type of the sequential buffer) from offset 0.
                () -> assertEquals(java.util.List.of(vertexBuffer + ".getIndexType()Lcom/mojang/blaze3d/vertex/VertexFormat$IndexType;",
                        renderSystem + ".drawElements(III)V"), calls(draw), "VertexBuffer.draw"),
                () -> assertEquals(1, fieldReads(draw, Opcodes.GETFIELD, "com/mojang/blaze3d/vertex/VertexFormat$Mode", "asGLMode"), "asGLMode"),
                () -> assertEquals(1, fieldReads(draw, Opcodes.GETFIELD, "com/mojang/blaze3d/vertex/VertexFormat$IndexType", "asGLType"), "asGLType"),
                () -> assertEquals(1, fieldReads(draw, Opcodes.GETFIELD, vertexBuffer, "indexCount"), "indexCount"),
                () -> assertTrue(calls(method(buffer, "getIndexType", "()Lcom/mojang/blaze3d/vertex/VertexFormat$IndexType;"))
                        .contains(renderSystem + "$AutoStorageIndexBuffer.type()Lcom/mojang/blaze3d/vertex/VertexFormat$IndexType;"),
                        () -> "getIndexType " + calls(method(buffer, "getIndexType", "()Lcom/mojang/blaze3d/vertex/VertexFormat$IndexType;"))),
                () -> assertEquals(java.util.List.of("com/mojang/blaze3d/platform/GlStateManager._drawElements(IIIJ)V"),
                        calls(method(load(renderSystem), "drawElements", "(III)V")), "RenderSystem.drawElements"),
                // Binding a VertexBuffer makes BufferUploader bind its own again; a sequential upload binds the shared
                // index buffer into the bound vertex array.
                () -> assertEquals(java.util.List.of("com/mojang/blaze3d/vertex/BufferUploader.invalidate()V",
                        "com/mojang/blaze3d/platform/GlStateManager._glBindVertexArray(I)V"), calls(method(buffer, "bind", "()V")), "bind"),
                () -> assertEquals(java.util.List.of("com/mojang/blaze3d/vertex/BufferUploader.invalidate()V",
                        "com/mojang/blaze3d/platform/GlStateManager._glBindVertexArray(I)V"), calls(method(buffer, "unbind", "()V")), "unbind"),
                () -> assertTrue(indices.contains(renderSystem + ".getSequentialBuffer(Lcom/mojang/blaze3d/vertex/VertexFormat$Mode;)L"
                        + renderSystem + "$AutoStorageIndexBuffer;") && indices.contains(renderSystem + "$AutoStorageIndexBuffer.bind(I)V"),
                        () -> "uploadIndexBuffer " + indices),
                // The animated-texture hook BatchedUploads calls in place of this upload.
                () -> method(uploader, "upload", "(" + mesh + ")L" + vertexBuffer + ";"));
    }

    /** The calls a method makes, in order, as owner.name+descriptor; render-thread assertions left out. */
    private static java.util.List<String> calls(MethodNode method) {
        java.util.List<String> calls = new java.util.ArrayList<>();
        for (AbstractInsnNode instruction : method.instructions) {
            if (!(instruction instanceof MethodInsnNode call)) continue;
            if (call.owner.equals("com/mojang/blaze3d/systems/RenderSystem") && call.name.equals("assertOnRenderThread")) continue;
            calls.add(call.owner + "." + call.name + call.desc);
        }
        return calls;
    }

    private static long fieldReads(MethodNode method, int opcode, String owner, String name) {
        long count = 0;
        for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof org.objectweb.asm.tree.FieldInsnNode access && access.getOpcode() == opcode
                    && access.owner.equals(owner) && access.name.equals(name)) count++;
        }
        return count;
    }

    @Test
    void translucentSort() throws IOException {
        String meshData = "com/mojang/blaze3d/vertex/MeshData";
        String sortQuads = "(Lcom/mojang/blaze3d/vertex/ByteBufferBuilder;Lcom/mojang/blaze3d/vertex/VertexSorting;)"
                + "Lcom/mojang/blaze3d/vertex/MeshData$SortState;";
        // NeoForge's compile overload with the additional renderers does the work; the vanilla one delegates to it.
        MethodNode compile = method(load("net/minecraft/client/renderer/chunk/SectionCompiler"), "compile",
                "(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderChunkRegion;"
                        + "Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;"
                        + "Ljava/util/List;)Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;");
        assertEquals(1, invocations(compile, Opcodes.INVOKEVIRTUAL, meshData, "sortQuads", sortQuads));
        // The order a VertexSorting returns is the order written: the fixed order goes through it.
        MethodNode buildSorted = method(load("com/mojang/blaze3d/vertex/MeshData$SortState"), "buildSortedIndexBuffer",
                "(Lcom/mojang/blaze3d/vertex/ByteBufferBuilder;Lcom/mojang/blaze3d/vertex/VertexSorting;)"
                        + "Lcom/mojang/blaze3d/vertex/ByteBufferBuilder$Result;");
        assertEquals(1, invocations(buildSorted, Opcodes.INVOKEINTERFACE, "com/mojang/blaze3d/vertex/VertexSorting", "sort",
                "([Lorg/joml/Vector3f;)[I"));
        ClassNode sorting = load("com/mojang/blaze3d/vertex/VertexSorting");
        assertEquals(1, sorting.methods.stream().filter(m -> (m.access & Opcodes.ACC_ABSTRACT) != 0).count(),
                "VertexSorting must stay a functional interface");
        MethodNode meshSort = method(load(meshData), "sortQuads", sortQuads);
        assertEquals(1, invocations(meshSort, Opcodes.INVOKEVIRTUAL, "com/mojang/blaze3d/vertex/MeshData$SortState",
                "buildSortedIndexBuffer", "(Lcom/mojang/blaze3d/vertex/ByteBufferBuilder;Lcom/mojang/blaze3d/vertex/VertexSorting;)"
                        + "Lcom/mojang/blaze3d/vertex/ByteBufferBuilder$Result;"));
        method(load(meshData), "drawState", "()Lcom/mojang/blaze3d/vertex/MeshData$DrawState;");
        method(load(meshData), "vertexBuffer", "()Ljava/nio/ByteBuffer;");
        ClassNode compiled = load("net/minecraft/client/renderer/chunk/SectionRenderDispatcher$CompiledSection");
        field(compiled, "transparencyState", "Lcom/mojang/blaze3d/vertex/MeshData$SortState;", false);
        method(compiled, "isEmpty", "(Lnet/minecraft/client/renderer/RenderType;)Z");
        ClassNode section = load("net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection");
        method(section, "getCompiled", "()Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$CompiledSection;");
        String resort = "(Lnet/minecraft/client/renderer/RenderType;Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher;)Z";
        method(section, "resortTransparency", resort);
        ClassNode levelRenderer = load("net/minecraft/client/renderer/LevelRenderer");
        assertEquals(1, invocations(method(levelRenderer, "renderSectionLayer",
                "(Lnet/minecraft/client/renderer/RenderType;DDDLorg/joml/Matrix4f;Lorg/joml/Matrix4f;)V"), Opcodes.INVOKEVIRTUAL,
                "net/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection", "resortTransparency", resort));
        method(levelRenderer, "allChanged", "()V");
    }
    @Test
    void radixQuadSort() throws IOException {
        ClassNode sorting = load("com/mojang/blaze3d/vertex/VertexSorting");
        MethodNode byDistance = method(sorting, "byDistance",
                "(Lcom/mojang/blaze3d/vertex/VertexSorting$DistanceFunction;)Lcom/mojang/blaze3d/vertex/VertexSorting;");
        assertTrue((byDistance.access & Opcodes.ACC_STATIC) != 0, "byDistance(DistanceFunction) must stay static");
        // The two other factories and both constants are built through it, so one injection covers every sorter.
        assertEquals(1, invocations(method(sorting, "byDistance", "(Lorg/joml/Vector3f;)Lcom/mojang/blaze3d/vertex/VertexSorting;"),
                Opcodes.INVOKESTATIC, "com/mojang/blaze3d/vertex/VertexSorting", "byDistance",
                "(Lcom/mojang/blaze3d/vertex/VertexSorting$DistanceFunction;)Lcom/mojang/blaze3d/vertex/VertexSorting;"));
        method(load("com/mojang/blaze3d/vertex/VertexSorting$DistanceFunction"), "apply", "(Lorg/joml/Vector3f;)F");
    }

    @Test
    void modelCubeCorners() throws IOException {
        ClassNode cube = load("net/minecraft/client/model/geom/ModelPart$Cube");
        method(cube, "compile", "(Lcom/mojang/blaze3d/vertex/PoseStack$Pose;Lcom/mojang/blaze3d/vertex/VertexConsumer;III)V");
        field(cube, "polygons", "[Lnet/minecraft/client/model/geom/ModelPart$Polygon;", true);
        ClassNode polygon = load("net/minecraft/client/model/geom/ModelPart$Polygon");
        field(polygon, "vertices", "[Lnet/minecraft/client/model/geom/ModelPart$Vertex;", true);
        field(polygon, "normal", "Lorg/joml/Vector3f;", true);
        ClassNode vertex = load("net/minecraft/client/model/geom/ModelPart$Vertex");
        field(vertex, "pos", "Lorg/joml/Vector3f;", true);
        field(vertex, "u", "F", true);
        field(vertex, "v", "F", true);
    }

    @Test
    void entityCollisions() throws IOException {
        method(load("net/minecraft/world/level/CommonLevelAccessor"), "getEntityCollisions",
                "(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;)Ljava/util/List;");
        ClassNode section = load("net/minecraft/world/level/entity/EntitySection");
        method(section, "add", "(Lnet/minecraft/world/level/entity/EntityAccess;)V");
        method(section, "remove", "(Lnet/minecraft/world/level/entity/EntityAccess;)Z");
        method(load("net/minecraft/world/level/Level"), "getEntities", "()Lnet/minecraft/world/level/entity/LevelEntityGetter;");
        field(load("net/minecraft/world/level/entity/LevelEntityGetterAdapter"), "sectionStorage",
                "Lnet/minecraft/world/level/entity/EntitySectionStorage;", true);
        method(load("net/minecraft/world/level/entity/EntitySectionStorage"), "forEachAccessibleNonEmptySection",
                "(Lnet/minecraft/world/phys/AABB;Lnet/minecraft/util/AbortableIterationConsumer;)V");
        // No class between Level and CommonLevelAccessor overrides the default method the mixin patches.
        for (String level : new String[]{"net/minecraft/world/level/Level", "net/minecraft/server/level/ServerLevel",
                "net/minecraft/client/multiplayer/ClientLevel"})
            assertTrue(load(level).methods.stream().noneMatch(m -> m.name.equals("getEntityCollisions")), level + " overrides getEntityCollisions");
        // Vanilla's test: the box inflated by 1e-7, sections from getEntities, predicate canCollideWith/canBeCollidedWith.
        MethodNode collisions = method(load("net/minecraft/world/level/EntityGetter"), "getEntityCollisions",
                "(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;)Ljava/util/List;");
        assertEquals(1, invocations(collisions, Opcodes.INVOKEVIRTUAL, "net/minecraft/world/phys/AABB", "inflate", "(D)Lnet/minecraft/world/phys/AABB;"));
        assertEquals(1, invocations(collisions, Opcodes.INVOKEINTERFACE, "net/minecraft/world/level/EntityGetter", "getEntities",
                "(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;Ljava/util/function/Predicate;)Ljava/util/List;"));
    }
    @Test
    void samplerLocations() throws IOException {
        ClassNode shader = load("net/minecraft/client/renderer/ShaderInstance");
        // Exactly one lookup in apply(): the sampler loop's; uniforms already use stored locations.
        assertEquals(1, invocations(method(shader, "apply", "()V"), Opcodes.INVOKESTATIC, "com/mojang/blaze3d/shaders/Uniform",
                "glGetUniformLocation", "(ILjava/lang/CharSequence;)I"));
        field(shader, "samplerNames", "Ljava/util/List;", true);
        field(shader, "samplerLocations", "Ljava/util/List;", true);
        // updateLocations fills samplerLocations in samplerNames order (one lookup per sampler and per uniform).
        assertEquals(2, invocations(method(shader, "updateLocations", "()V"), Opcodes.INVOKESTATIC, "com/mojang/blaze3d/shaders/Uniform",
                "glGetUniformLocation", "(ILjava/lang/CharSequence;)I"));
    }
    @Test
    void dx12UnusedGl() throws IOException {
        ClassNode shader = load("net/minecraft/client/renderer/ShaderInstance");
        assertEquals(1, invocations(method(shader, "apply", "()V"), Opcodes.INVOKESTATIC, "com/mojang/blaze3d/shaders/ProgramManager",
                "glUseProgram", "(I)V"));
        field(shader, "lastProgramId", "I", false);
        ClassNode uniform = load("com/mojang/blaze3d/shaders/Uniform");
        for (String name : new String[]{"uploadAsInteger", "uploadAsFloat", "uploadAsMatrix"}) method(uniform, name, "()V");
        method(uniform, "uploadInteger", "(II)V");
        // upload() sends every value on every call (vanilla's dirty test is empty), so nothing is lost by skipping a send.
        MethodNode upload = method(uniform, "upload", "()V");
        assertEquals(1, invocations(upload, Opcodes.INVOKESPECIAL, "com/mojang/blaze3d/shaders/Uniform", "uploadAsFloat", "()V")
                + invocations(upload, Opcodes.INVOKEVIRTUAL, "com/mojang/blaze3d/shaders/Uniform", "uploadAsFloat", "()V"));
        assertTrue(upload.instructions.size() > 0);
        ClassNode buffer = load("com/mojang/blaze3d/vertex/VertexBuffer");
        String glBufferData = "(ILjava/nio/ByteBuffer;I)V";
        assertEquals(1, invocations(method(buffer, "uploadVertexBuffer",
                "(Lcom/mojang/blaze3d/vertex/MeshData$DrawState;Ljava/nio/ByteBuffer;)Lcom/mojang/blaze3d/vertex/VertexFormat;"),
                Opcodes.INVOKESTATIC, "com/mojang/blaze3d/systems/RenderSystem", "glBufferData", glBufferData));
        assertEquals(1, invocations(method(buffer, "uploadIndexBuffer",
                "(Lcom/mojang/blaze3d/vertex/MeshData$DrawState;Ljava/nio/ByteBuffer;)Lcom/mojang/blaze3d/systems/RenderSystem$AutoStorageIndexBuffer;"),
                Opcodes.INVOKESTATIC, "com/mojang/blaze3d/systems/RenderSystem", "glBufferData", glBufferData));
        field(load("com/mojang/blaze3d/vertex/VertexFormat"), "immediateDrawVertexBuffer", "Lcom/mojang/blaze3d/vertex/VertexBuffer;", false);
        // clear() unbinds the program and resets the cache, so the next apply binds again.
        assertEquals(1, invocations(method(shader, "clear", "()V"), Opcodes.INVOKESTATIC, "com/mojang/blaze3d/shaders/ProgramManager",
                "glUseProgram", "(I)V"));
        assertEquals(2, invocations(method(load("net/minecraft/client/renderer/texture/AbstractTexture"), "setFilter", "(ZZ)V"),
                Opcodes.INVOKESTATIC, "com/mojang/blaze3d/platform/GlStateManager", "_texParameter", "(III)V"));
        assertEquals(1, invocations(method(load("com/mojang/blaze3d/platform/GlStateManager"), "_texParameter", "(III)V"),
                Opcodes.INVOKESTATIC, "org/lwjgl/opengl/GL11", "glTexParameteri", "(III)V"));
    }
}
