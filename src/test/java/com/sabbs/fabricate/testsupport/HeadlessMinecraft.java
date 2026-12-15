package com.sabbs.fabricate.testsupport;

import net.minecraft.SharedConstants;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * Initialises the vanilla registries in-process so {@code Items.*} and
 * {@code BuiltInRegistries.ITEM} are usable from plain JUnit tests, and provides
 * stand-in items for modded ids.
 *
 * <p>This does NOT start a client, a server, a world, or a window. It is the
 * same bootstrap Mojang's data generators use.
 *
 * <p>Stand-ins: a pack's mod items are not in the vanilla registry. Creating an
 * {@link Item} registers an intrusive holder, and Forge refuses that once the item
 * registry is frozen ("Registry is already frozen"). So the first time a stand-in is
 * needed, the item registry is unfrozen and left unfrozen for the rest of the test JVM.
 * Stand-ins are registered under their mod id, as a loaded mod's items would be; vanilla ids
 * are never replaced.
 */
public final class HeadlessMinecraft {

    private static boolean booted;
    private static boolean itemRegistryUnfrozen;
    private static final Map<String, Item> STAND_INS = new HashMap<>();

    private HeadlessMinecraft() {}

    public static synchronized void ensureBootstrapped() {
        if (booted) return;
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        booted = true;
    }

    /**
     * The stand-in item for a modded id (created on first request, then reused). Ids are
     * normalised by the caller; this must only be given ids outside the vanilla registry.
     */
    public static synchronized Item standInItem(String id) {
        ensureBootstrapped();
        Item existing = STAND_INS.get(id);
        if (existing != null) return existing;
        unfreezeItemRegistry();
        // Registered, not just constructed: Forge's ItemStack needs a registry delegate for
        // every item (ItemStack.<init> -> ForgeRegistry.getDelegateOrThrow), so the planner's
        // getDefaultInstance() fails on an unregistered item.
        Item standIn = Registry.register(BuiltInRegistries.ITEM, new ResourceLocation(id),
            new Item(new Item.Properties()));
        STAND_INS.put(id, standIn);
        return standIn;
    }

    /** How many stand-in items exist in this JVM. */
    public static synchronized int standInCount() {
        return STAND_INS.size();
    }

    /**
     * Opens Forge's item registry for registration. It has two independent locks: vanilla's
     * {@code frozen} (cleared with Forge's own unfreeze()) and Forge's {@code locked}, which
     * Forge sets once loading is done and offers no way to clear. Both are cleared reflectively.
     * This ties the harness to Forge 47.3.0 (the version in build.gradle). If that changes,
     * the failure is loud: the reflective lookups throw.
     */
    private static void unfreezeItemRegistry() {
        if (itemRegistryUnfrozen) return;
        Object registry = BuiltInRegistries.ITEM;
        try {
            Method unfreeze = registry.getClass().getMethod("unfreeze");
            unfreeze.setAccessible(true);
            unfreeze.invoke(registry);

            Field locked = findField(registry.getClass(), "locked");
            locked.setAccessible(true);
            locked.setBoolean(registry, false);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot open the item registry for mod stand-ins; "
                + "Forge internals changed from 47.3.0?", e);
        }
        itemRegistryUnfrozen = true;
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // keep walking up
            }
        }
        throw new NoSuchFieldException(name);
    }
}
