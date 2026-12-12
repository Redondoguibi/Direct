"""Benchmark scenes, as datapacks added to a COPY of a bench world (never a player's world). Used for the 1.9.9
measurements (fog occlusion, batched entities, translucent sort) and the CPU profile of 12/12/2026. Each scene is
built 5 s after the player arrives and then says 'bench scene ready' in chat (a capture script can wait for it).

nether-prep: spectator at (0, 70, 0) in the Nether, to generate the Nether chunks once (copy that world afterwards).
nether X Y Z YAW PITCH: spectator at that Nether position (the measurements used -55.5 72.5 40.5 315 5).
water: spectator inside an 11x9x11 block of water held by a barrier shell, 35 blocks over the bench point, looking at
       the bench view: the camera is under water, so the vanilla water fog applies.
ents: 80 armour stands in enchanted armour with name tags, 80 mobs of 16 kinds (villager professions, horses with
      markings and armour, collared wolves and cats, charged creepers, slimes, endermen...), 240 item and glow item
      frames (enchanted and translucent items), 80 signs of 4 woods, 40 patterned banners, 20 chests, 20 shulker
      boxes, 40 heads, enchanting tables, conduits, bells and decorated pots.
glass: a water pool, ice over water, three stacked stained-glass floors, a glass wall and panes; the camera moves
       between the floors at tick 440.
mobs: 360 mobs with AI (cows, sheep, pigs, chickens, villagers, wolves, cats, horses, bees, zombies, rabbits, goats)
      in a walled pen, for the integrated server's tick time (benchfps 1.2.0 logs it).
mobfarm: the same 360 mobs, invulnerable, crowded in a 20x15 pen (a mob farm).

Usage: python -I scenes.py <case>/saves/bench <scene> [args]
"""
import json
import sys
from pathlib import Path

X, Y, Z = -26, 180, -35  # the benchmark world's player column


def tick_lines(tp):
    return ("execute if entity @a run scoreboard players add #state bench 1\n"
            "execute if score #state bench matches 1 run gamemode spectator @a\n"
            f"execute if score #state bench matches 1 run {tp}\n"
            "execute if score #state bench matches 100 run function bench:build\n"
            f"execute if score #state bench matches 120 run {tp}\n"
            "execute if score #state bench matches 120 run say bench scene ready\n")


def enchanted(item, enchantment="minecraft:protection"):
    return '{id:"minecraft:%s",count:1,components:{"minecraft:enchantments":{levels:{"%s":3}}}}' % (item, enchantment)


def ents(out):
    floor = [f"fill {X - 20} {Y} {Z} {X + 20} {Y + 10} {Z + 30} air",
             f"fill {X - 20} {Y - 1} {Z} {X + 20} {Y - 1} {Z + 30} minecraft:smooth_stone"]
    out.extend(floor)
    kill = ["kill @e[type=!player]"]
    out[:0] = kill
    # Row z+2: chests and shulker boxes alternating (different textures side by side).
    colors = ["white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray", "cyan", "purple",
              "blue", "brown", "green", "red", "black"]
    for i in range(40):
        x = X - 20 + i
        block = "chest[facing=north]" if i % 2 == 0 else f"{colors[i % len(colors)]}_shulker_box[facing=up]"
        out.append(f"setblock {x} {Y} {Z + 2} minecraft:{block}")
    # Row z+3: standing banners with patterns.
    patterns = ["stripe_top", "cross", "border", "creeper", "skull", "flower", "gradient", "rhombus", "bricks", "globe"]
    for i in range(40):
        base = colors[i % len(colors)]
        layers = ",".join('{pattern:"minecraft:%s",color:"%s"}' % (patterns[(i + k) % len(patterns)], colors[(i * 3 + k + 5) % len(colors)])
                          for k in range(3))
        out.append(f"setblock {X - 20 + i} {Y} {Z + 3} minecraft:{base}_banner[rotation=8]{{patterns:[{layers}]}}")
    # Rows z+5, z+6: signs of four woods.
    woods = ["oak", "birch", "spruce", "dark_oak"]
    for i in range(80):
        x, z = X - 20 + (i % 40), Z + 5 + (i // 40)
        out.append(f"setblock {x} {Y} {z} minecraft:{woods[i % 4]}_sign[rotation=8]{{front_text:{{messages:"
                   f"""['"Sign {i}"','"second line"','"third line"','"fourth"']}}}}""")
    # Grid z+8 .. z+20: armour stands and mobs alternating.
    armor = ["leather", "chainmail", "iron", "golden", "diamond", "netherite"]
    mobs = mob_list()
    stand = mob = 0
    for i in range(160):
        x, z = X - 15 + (i % 20) * 1.6, Z + 8 + (i // 20) * 1.6
        common = "NoAI:1b,Silent:1b,Invulnerable:1b,PersistenceRequired:1b,NoGravity:1b,Rotation:[180f,0f]"
        if (i + i // 20) % 2 == 0:
            kind = armor[stand % len(armor)]
            items = ",".join(enchanted(f"{kind}_{part}") for part in ("boots", "leggings", "chestplate", "helmet"))
            hand = enchanted("diamond_sword", "minecraft:sharpness")
            out.append(f"summon armor_stand {x:.1f} {Y} {z:.1f} {{Invulnerable:1b,NoGravity:1b,ShowArms:1b,"
                       f"Rotation:[{180 + (stand * 37) % 60 - 30}f,0f],ArmorItems:[{items}],HandItems:[{hand},{{}}],"
                       f"CustomName:'\"Stand {stand}\"',CustomNameVisible:1b}}")
            stand += 1
        else:
            kind, extra = mobs[mob % len(mobs)]
            name = f",CustomName:'\"Mob {mob}\"',CustomNameVisible:1b" if mob % 2 == 0 else ""
            out.append(f"summon {kind} {x:.1f} {Y} {z:.1f} {{{common}{name}{',' if extra else ''}{extra}}}")
            mob += 1
    # Row z+22: heads; row z+24: enchanting tables, conduits, bells, decorated pots.
    heads = ["creeper_head", "zombie_head", "skeleton_skull", "wither_skeleton_skull", "dragon_head", "piglin_head", "player_head"]
    for i in range(40):
        out.append(f"setblock {X - 20 + i} {Y} {Z + 22} minecraft:{heads[i % len(heads)]}[rotation=8]")
    special = ["enchanting_table", "conduit", "bell[attachment=floor,facing=north]", "decorated_pot[facing=north]"]
    for i in range(20):
        out.append(f"setblock {X - 20 + i * 2} {Y} {Z + 24} minecraft:{special[i % len(special)]}")
    # Wall z+29 with 240 frames (every third a glow frame).
    out.append(f"fill {X - 20} {Y} {Z + 29} {X + 19} {Y + 8} {Z + 29} minecraft:oak_planks")
    things = ['{id:"minecraft:diamond_sword",count:1,components:{"minecraft:enchantments":{levels:{"minecraft:sharpness":5}}}}',
              '{id:"minecraft:enchanted_golden_apple",count:1}', '{id:"minecraft:red_stained_glass",count:1}',
              '{id:"minecraft:tinted_glass",count:1}', '{id:"minecraft:slime_block",count:1}', '{id:"minecraft:honey_block",count:1}',
              '{id:"minecraft:ice",count:1}', '{id:"minecraft:compass",count:1}', '{id:"minecraft:trident",count:1}',
              '{id:"minecraft:shield",count:1}', '{id:"minecraft:bow",count:1,components:{"minecraft:enchantments":{levels:{"minecraft:power":2}}}}',
              '{id:"minecraft:oak_log",count:1}', '{id:"minecraft:blue_stained_glass_pane",count:1}', '{id:"minecraft:book",count:1}']
    for i in range(240):
        x, y = X - 20 + i % 40, Y + 2 + i // 40
        frame = "glow_item_frame" if i % 3 == 0 else "item_frame"
        out.append(f'summon {frame} {x} {y} {Z + 28} {{Facing:2b,Invulnerable:1b,Fixed:1b,Item:{things[i % len(things)]}}}')


def mob_list():
    owner = "Owner:[I;1,2,3,4]"
    professions = ["farmer", "librarian", "cleric", "armorer", "weaponsmith", "fisherman", "fletcher", "toolsmith"]
    types = ["plains", "desert", "jungle", "snow", "swamp", "taiga", "savanna"]
    out = []
    for k in range(4):
        out.append(("villager", 'VillagerData:{profession:"minecraft:%s",level:%d,type:"minecraft:%s"}'
                    % (professions[k * 2 % 8], k + 2, types[k % 7])))
    armor = ',ArmorItems:[%s,%s,%s,%s]' % tuple(enchanted(f"iron_{p}") for p in ("boots", "leggings", "chestplate", "helmet"))
    out += [
        ("horse", 'Variant:%d,SaddleItem:{id:"minecraft:saddle",count:1},body_armor_item:{id:"minecraft:diamond_horse_armor",count:1}' % (2 | 3 << 8)),
        ("wolf", f"{owner},CollarColor:14b"),
        ("cat", f'{owner},CollarColor:3b,variant:"minecraft:black"'),
        ("sheep", "Color:3b"),
        ("creeper", "powered:1b"),
        ("slime", "Size:1"),
        ("enderman", ""),
        ("spider", ""),
        ("zombie", armor[1:]),
        ("stray", ""),
        ("drowned", ""),
        ("pig", "Saddle:1b"),
        ("villager", 'VillagerData:{profession:"minecraft:cartographer",level:5,type:"minecraft:taiga"}'),
        ("horse", 'Variant:%d' % (5 | 4 << 8)),
        ("mooshroom", 'Type:"red"'),
        ("fox", 'Type:"snow"'),
    ]
    return out


def main():
    save, scene = Path(sys.argv[1]), sys.argv[2]
    if not (save / "level.dat").is_file():
        raise SystemExit(f"not a world: {save}")
    pack = save / "datapacks" / f"bench-{scene}"
    functions = pack / "data" / "bench" / "function"
    tags = pack / "data" / "minecraft" / "tags" / "function"
    functions.mkdir(parents=True)
    tags.mkdir(parents=True)
    (pack / "pack.mcmeta").write_text(json.dumps({"pack": {"pack_format": 48, "description": f"bench {scene}"}}))
    (tags / "load.json").write_text(json.dumps({"values": ["bench:load"]}))
    (tags / "tick.json").write_text(json.dumps({"values": ["bench:tick"]}))
    (functions / "load.mcfunction").write_text("scoreboard objectives add bench dummy\nscoreboard players set #state bench 0\n")
    out = []
    if scene == "nether-prep":
        tp = "execute in minecraft:the_nether run tp @a 0 70 0 0 0"
    elif scene == "nether":
        x, y, z, yaw, pitch = sys.argv[3:8]
        tp = f"execute in minecraft:the_nether run tp @a {x} {y} {z} {yaw} {pitch}"
    elif scene == "water":
        wx, wy, wz = -26, 100, -35
        tp = f"tp @a {wx}.5 {wy} {wz}.5 -38.1 18.3"
        out = [f"fill {wx - 6} {wy - 4} {wz - 6} {wx + 6} {wy + 6} {wz + 6} minecraft:barrier hollow",
               f"fill {wx - 5} {wy - 3} {wz - 5} {wx + 5} {wy + 5} {wz + 5} minecraft:water"]
    elif scene == "ents":
        tp = f"tp @a {X} {Y + 9} {Z - 6} 0 28"
        ents(out)
    elif scene == "mobs":
        # Server-side load: 360 mobs with AI in a walled pen on the sky platform (cows, sheep, pigs, chickens,
        # villagers, wolves, cats, horses, bees and zombies), camera above.
        tp = f"tp @a {X} {Y + 16} {Z - 8} 0 40"
        out += ["kill @e[type=!player]",
                f"fill {X - 21} {Y - 1} {Z - 1} {X + 21} {Y + 3} {Z + 31} air",
                f"fill {X - 21} {Y - 1} {Z - 1} {X + 21} {Y - 1} {Z + 31} minecraft:grass_block",
                f"fill {X - 21} {Y} {Z - 1} {X + 21} {Y + 2} {Z + 31} minecraft:stone_bricks hollow",
                f"fill {X - 20} {Y + 2} {Z} {X + 20} {Y + 2} {Z + 30} minecraft:air"]
        kinds = ["cow", "sheep", "pig", "chicken", "villager", "wolf", "cat", "horse", "bee", "zombie", "rabbit", "goat"]
        for i in range(360):
            x, z = X - 19 + (i % 30) * 1.3, Z + 1 + (i // 30) * 2.4
            out.append(f"summon {kinds[i % len(kinds)]} {x:.1f} {Y} {z:.1f} {{PersistenceRequired:1b}}")
    elif scene == "mobfarm":
        # A crowded mob farm: the same 360 mobs (invulnerable, so cramming does not thin them out) in a 20x15 pen.
        tp = f"tp @a {X} {Y + 14} {Z - 6} 0 50"
        out += ["kill @e[type=!player]",
                f"fill {X - 11} {Y - 1} {Z - 1} {X + 10} {Y + 3} {Z + 16} air",
                f"fill {X - 11} {Y - 1} {Z - 1} {X + 10} {Y - 1} {Z + 16} minecraft:grass_block",
                f"fill {X - 11} {Y} {Z - 1} {X + 10} {Y + 2} {Z + 16} minecraft:stone_bricks hollow",
                f"fill {X - 10} {Y + 2} {Z} {X + 9} {Y + 2} {Z + 15} minecraft:air"]
        kinds = ["cow", "sheep", "pig", "chicken", "villager", "wolf", "cat", "horse", "bee", "zombie", "rabbit", "goat"]
        for i in range(360):
            x, z = X - 9.5 + (i % 18) * 1.05, Z + 0.5 + (i // 18) * 0.7
            out.append(f"summon {kinds[i % len(kinds)]} {x:.2f} {Y} {z:.2f} {{PersistenceRequired:1b,Invulnerable:1b}}")
    elif scene == "glass":
        # Translucent faces in one plane (water pool), in parallel planes (ice over water, three stacked stained-glass
        # floors) and in other shapes (glass block walls, panes). Camera above for the first pictures, then between
        # the floors looking up (tick 440).
        tp = f"tp @a {X} {Y + 12} {Z - 6} 0 35"
        out += [f"fill {X - 20} {Y - 2} {Z} {X + 20} {Y + 14} {Z + 30} air",
                f"fill {X - 20} {Y - 2} {Z} {X + 20} {Y - 2} {Z + 30} minecraft:smooth_stone",
                f"fill {X - 20} {Y - 1} {Z} {X + 20} {Y - 1} {Z + 30} minecraft:stone_bricks",
                f"fill {X - 19} {Y - 1} {Z + 1} {X + 19} {Y - 1} {Z + 29} minecraft:water",
                f"fill {X - 19} {Y} {Z + 1} {X + 19} {Y} {Z + 29} minecraft:stone_bricks",
                f"fill {X - 18} {Y} {Z + 2} {X + 18} {Y} {Z + 28} minecraft:air",
                f"fill {X - 17} {Y} {Z + 2} {X} {Y} {Z + 14} minecraft:ice",
                f"fill {X - 12} {Y + 3} {Z + 4} {X + 6} {Y + 3} {Z + 22} minecraft:light_blue_stained_glass",
                f"fill {X - 6} {Y + 6} {Z + 8} {X + 12} {Y + 6} {Z + 26} minecraft:red_stained_glass",
                f"fill {X - 16} {Y + 9} {Z + 12} {X + 2} {Y + 9} {Z + 28} minecraft:lime_stained_glass",
                f"fill {X + 14} {Y} {Z + 4} {X + 14} {Y + 8} {Z + 26} minecraft:glass",
                f"fill {X - 18} {Y} {Z + 6} {X - 18} {Y + 6} {Z + 24} minecraft:magenta_stained_glass_pane",
                f"fill {X + 8} {Y} {Z + 18} {X + 12} {Y + 4} {Z + 22} minecraft:orange_stained_glass",
                f"fill {X + 9} {Y + 1} {Z + 19} {X + 11} {Y + 3} {Z + 21} minecraft:air"]
        tick = tick_lines(tp) + (f"execute if score #state bench matches 440 run tp @a {X - 3} {Y + 4.5} {Z + 6} 20 -40\n"
                                 "execute if score #state bench matches 440 run say bench camera moved\n")
        (functions / "tick.mcfunction").write_text(tick)
        (functions / "build.mcfunction").write_text("\n".join(out) + "\n")
        print(f"{pack}: {len(out)} commands")
        return
    else:
        raise SystemExit(f"unknown scene {scene}")
    (functions / "tick.mcfunction").write_text(tick_lines(tp))
    (functions / "build.mcfunction").write_text("\n".join(out) + "\n")
    print(f"{pack}: {len(out)} commands")


if __name__ == "__main__":
    main()
