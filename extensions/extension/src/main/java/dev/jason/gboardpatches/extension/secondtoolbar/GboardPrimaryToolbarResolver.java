package dev.jason.gboardpatches.extension.secondtoolbar;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;

import dev.jason.gboardpatches.extension.accesspoint.GboardAccessPointContributionsRuntime;
import dev.jason.gboardpatches.extension.secondtoolbar.GboardSecondToolbarConfig.CatalogEntry;
import dev.jason.gboardpatches.extension.secondtoolbar.GboardSecondToolbarRuntime.ToolbarButton;

/**
 * Resolves the live leftmost primary toolbar token and renders a {@link ToolbarButton} for any
 * quick-chip target token without duplicating Gboard's internal click dispatch.
 */
final class GboardPrimaryToolbarResolver {
    private static final String ACCESS_POINTS_MENU_TOKEN = "access_points_menu";

    private GboardPrimaryToolbarResolver() {
    }

    static String resolveFirstPrimaryBarToken() {
        Object controller = GboardAccessPointContributionsRuntime.activeController();
        return resolveFirstPrimaryBarToken(controller);
    }

    static String resolveFirstPrimaryBarToken(Object controller) {
        if (controller == null) {
            return "";
        }
        List<?> barItems = readPrimaryBarItems(controller);
        if (barItems != null) {
            String token = pickFirstEligibleToken(barItems);
            if (!token.isEmpty()) {
                return token;
            }
        }
        List<?> fallbackItems = readOrderedFallbackItems(controller);
        if (fallbackItems != null) {
            return pickFirstEligibleToken(fallbackItems);
        }
        return "";
    }

    static ToolbarButton resolveButton(
            Context context,
            String token,
            List<CatalogEntry> catalog) {
        if (context == null || token == null || token.trim().isEmpty()) {
            return null;
        }
        String normalized = token.trim();
        CatalogEntry entry = findCatalogEntry(catalog, normalized);
        Object controller = GboardAccessPointContributionsRuntime.activeController();
        Object descriptor = findLiveDescriptor(controller, normalized);

        String label = resolveLabel(context, descriptor, entry, normalized);
        boolean disabled = descriptor != null && isDescriptorDisabled(descriptor);
        Drawable icon = resolveLiveDescriptorIcon(context, descriptor);
        if (icon == null) {
            CatalogEntry iconEntry = entry != null
                    ? entry
                    : new CatalogEntry(normalized, label, 0, "");
            icon = GboardSecondToolbarEditorDialog.resolveIcon(
                    context, context.getResources(), iconEntry, normalized, Color.WHITE);
        }
        return new ToolbarButton(normalized, label, icon, disabled);
    }

    private static List<?> readPrimaryBarItems(Object controller) {
        // Primary target in Gboard 18.5.4: Lmwv;->e(Lmtu;)Lwns; with Lmtu;->a:Lmtu; (BAR).
        for (Method method : controller.getClass().getDeclaredMethods()) {
            if (!"e".equals(method.getName()) || method.getParameterCount() != 1) {
                continue;
            }
            if (!List.class.isAssignableFrom(method.getReturnType())) {
                continue;
            }
            Class<?> holderType = method.getParameterTypes()[0];
            Object barHolder = readStaticField(holderType, "a", holderType);
            if (barHolder == null) {
                continue;
            }
            try {
                method.setAccessible(true);
                Object result = method.invoke(controller, barHolder);
                if (result instanceof List<?> list) {
                    return list;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static List<?> readOrderedFallbackItems(Object controller) {
        // Fallback target in Gboard 18.5.4: Lmwv;->w()Ljava/util/List;.
        for (Method method : controller.getClass().getDeclaredMethods()) {
            if (!"w".equals(method.getName()) || method.getParameterCount() != 0) {
                continue;
            }
            if (!List.class.isAssignableFrom(method.getReturnType())) {
                continue;
            }
            try {
                method.setAccessible(true);
                Object result = method.invoke(controller);
                if (result instanceof List<?> list) {
                    return list;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static String pickFirstEligibleToken(List<?> items) {
        for (Object item : items) {
            String token = extractToken(item);
            if (isEligiblePrimaryToken(token)) {
                return token;
            }
        }
        return "";
    }

    private static String extractToken(Object item) {
        if (item == null) {
            return "";
        }
        if (item instanceof String text) {
            return text.trim();
        }
        // Descriptor class Lmtr; exposes public final b:Ljava/lang/String; token.
        Object tokenObj = readInstanceField(item, "b");
        if (tokenObj instanceof String text) {
            return text.trim();
        }
        String fallback = String.valueOf(item).trim();
        return fallback.contains("@") ? "" : fallback;
    }

    private static boolean isEligiblePrimaryToken(String token) {
        if (token == null || token.isEmpty()) {
            return false;
        }
        return !ACCESS_POINTS_MENU_TOKEN.equals(token)
                && !GboardSecondToolbarConfig.TOOLBAR_TOGGLE_TOKEN.equals(token);
    }

    private static Object findLiveDescriptor(Object controller, String token) {
        if (controller == null || token == null) {
            return null;
        }
        // Primary target in Gboard 18.5.4: Lmwv;->h:Laze; (implements Map<String, Lmtr>).
        Object mapObj = readInstanceField(controller, "h");
        if (mapObj instanceof Map<?, ?> map) {
            Object found = map.get(token);
            if (found != null) {
                return found;
            }
        }
        for (Field field : controller.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())
                    || !Map.class.isAssignableFrom(field.getType())) {
                continue;
            }
            try {
                field.setAccessible(true);
                Object candidate = field.get(controller);
                if (candidate instanceof Map<?, ?> map) {
                    Object found = map.get(token);
                    if (found != null) {
                        return found;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static String resolveLabel(
            Context context,
            Object descriptor,
            CatalogEntry entry,
            String token) {
        CatalogEntry effectiveEntry = entry;
        if (descriptor != null) {
            int labelResId = readIntField(descriptor, "e");
            Object rawLabelObj = readInstanceField(descriptor, "f");
            String rawLabel = rawLabelObj instanceof String s ? s : "";
            int iconResId = readIntField(descriptor, "c");
            if (labelResId != 0 || !rawLabel.isEmpty()) {
                effectiveEntry = new CatalogEntry(
                        token,
                        rawLabel.isEmpty() && entry != null ? entry.label : rawLabel,
                        iconResId != 0 ? iconResId : (entry != null ? entry.iconResId : 0),
                        entry != null ? entry.iconResName : "",
                        labelResId != 0 ? labelResId : (entry != null ? entry.labelResId : 0));
            }
        }
        return GboardSecondToolbarEditorDialog.resolveLabel(
                context, context.getResources(), effectiveEntry, token);
    }

    private static Drawable resolveLiveDescriptorIcon(Context context, Object descriptor) {
        if (descriptor == null || context == null) {
            return null;
        }
        // Lmtr;->d:Landroid/graphics/drawable/Icon;
        Object iconObj = readInstanceField(descriptor, "d");
        if (iconObj instanceof Icon icon) {
            try {
                Drawable loaded = icon.loadDrawable(context);
                if (loaded != null) {
                    return loaded.mutate();
                }
            } catch (Throwable ignored) {
            }
        }
        int iconResId = readIntField(descriptor, "c");
        if (iconResId != 0) {
            try {
                Drawable loaded = context.getDrawable(iconResId);
                if (loaded != null) {
                    return loaded.mutate();
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static boolean isDescriptorDisabled(Object descriptor) {
        try {
            Method pMethod = descriptor.getClass().getDeclaredMethod("p");
            if (pMethod.getReturnType() == boolean.class) {
                pMethod.setAccessible(true);
                Object result = pMethod.invoke(descriptor);
                return Boolean.TRUE.equals(result);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static CatalogEntry findCatalogEntry(List<CatalogEntry> catalog, String token) {
        if (catalog == null) {
            return null;
        }
        for (CatalogEntry entry : catalog) {
            if (entry != null && token.equals(entry.token)) {
                return entry;
            }
        }
        return null;
    }

    private static Object readStaticField(Class<?> owner, String name, Class<?> expectedType) {
        if (owner == null) {
            return null;
        }
        try {
            Field field = owner.getDeclaredField(name);
            if (Modifier.isStatic(field.getModifiers())
                    && expectedType.isAssignableFrom(field.getType())) {
                field.setAccessible(true);
                return field.get(null);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object readInstanceField(Object target, String name) {
        if (target == null) {
            return null;
        }
        Class<?> cls = target.getClass();
        while (cls != null && cls != Object.class) {
            try {
                Field field = cls.getDeclaredField(name);
                if (!Modifier.isStatic(field.getModifiers())) {
                    field.setAccessible(true);
                    return field.get(target);
                }
            } catch (Throwable ignored) {
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    private static int readIntField(Object target, String name) {
        Object val = readInstanceField(target, name);
        return val instanceof Integer i ? i.intValue() : 0;
    }
}
