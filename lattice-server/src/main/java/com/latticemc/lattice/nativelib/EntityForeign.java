package com.latticemc.lattice.nativelib;

final class EntityForeign {
    private EntityForeign() {}

    static boolean isNativeAccessEnabled() {
        try {
            return (boolean) Module.class.getMethod("isNativeAccessEnabled")
                .invoke(EntityForeign.class.getModule());
        } catch (NoSuchMethodException java21) {
            return false;
        } catch (ReflectiveOperationException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    static <T> T load(Class<T> type, String implementation) {
        if (!LatticeNative.isEntityFfmAllowed()) {
            return null;
        }
        return loadBinding(type, implementation);
    }

    static <T> T loadBinding(Class<T> type, String implementation) {
        try {
            return Class.forName(EntityForeign.class.getPackageName() + "." + implementation)
                .asSubclass(type).getDeclaredConstructor().newInstance();
        } catch (ClassNotFoundException absentFromBuild) {
            return null;
        } catch (ReflectiveOperationException error) {
            throw new ExceptionInInitializerError(error);
        }
    }
}
