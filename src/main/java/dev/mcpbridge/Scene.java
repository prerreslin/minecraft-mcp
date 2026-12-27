package dev.mcpbridge;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Interaction;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/** What the spatial tools (look, walk) need to know about the world beyond plain blocks. */
final class Scene {
    /** A block that draws nothing. The client swaps in a check that also sees empty resource pack models. */
    static volatile Predicate<BlockState> invisible = s -> s.getRenderShape() == RenderShape.INVISIBLE && s.getFluidState().isEmpty();

    /** A line of sight: what a player looks through, barriers and empty models included, does not stop it. */
    static ClipContext sight(Vec3 eye, Vec3 to, Entity viewer) {
        return new ClipContext(eye, to, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, viewer) {
            @Override
            public VoxelShape getBlockShape(BlockState state, BlockGetter level, BlockPos pos) {
                return invisible.test(state) ? Shapes.empty() : super.getBlockShape(state, level, pos);
            }
        };
    }

    /** An item_display (box = null, pos = model origin) or an interaction entity (pos = feet). */
    record Thing(boolean interaction, Vec3 pos, AABB box, String name, String tags, Integer zid, int model, String item) {
        String describe() {
            return (interaction ? "interaction" : "item_display " + item + (model != 0 ? " cmd=" + model : ""))
                    + (name.isEmpty() ? "" : " \"" + name + "\"") + (tags.isEmpty() ? "" : " tags=" + tags) + (zid == null ? "" : " zid=" + zid);
        }
    }

    /** Without displays nothing is serialised to NBT. */
    static List<Thing> things(ServerLevel level, AABB area, boolean displays) {
        Objective zid = level.getScoreboard().getObjective("zid");
        List<Thing> out = new ArrayList<>();
        for (Entity e : level.getEntities((Entity) null, area, e -> e instanceof Interaction || displays && e instanceof Display.ItemDisplay)) {
            String name = e.getCustomName() == null ? "" : e.getCustomName().getString();
            String tags = String.join(",", e.getTags());
            Integer score = zid != null && level.getScoreboard().hasPlayerScore(e.getScoreboardName(), zid)
                    ? level.getScoreboard().getOrCreatePlayerScore(e.getScoreboardName(), zid).getScore() : null;
            if (e instanceof Interaction) {
                out.add(new Thing(true, e.position(), e.getBoundingBox(), name, tags, score, 0, ""));
                continue;
            }
            // Display getters are private; NBT has the same data.
            CompoundTag nbt = e.saveWithoutId(new CompoundTag());
            ListTag t = nbt.getCompound("transformation").getList("translation", Tag.TAG_FLOAT);
            Vector3f off = t.size() == 3 ? new Vector3f(t.getFloat(0), t.getFloat(1), t.getFloat(2)) : new Vector3f();
            off.rotateX((float) Math.toRadians(e.getXRot())).rotateY((float) Math.toRadians(-e.getYRot()));
            CompoundTag item = nbt.getCompound("item");
            out.add(new Thing(false, e.position().add(off.x, off.y, off.z), null, name, tags, score,
                    item.getCompound("tag").getInt("CustomModelData"), item.getString("id").replace("minecraft:", "")));
        }
        return out;
    }
}
