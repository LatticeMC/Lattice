package com.latticemc.lattice.nativelib;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;

final class EntityDowncalls {
    private static final Linker LINKER = nativeLinker();
    private static final SymbolLookup SYMBOLS = LINKER == null ? null : SymbolLookup.loaderLookup();

    private EntityDowncalls() {}

    static MethodHandle find(String name, FunctionDescriptor descriptor, Linker.Option... options) {
        if (SYMBOLS == null) {
            return null;
        }
        return SYMBOLS.find(name).map(address -> LINKER.downcallHandle(address, descriptor, options)).orElse(null);
    }

    private static Linker nativeLinker() {
        if (!EntityDowncalls.class.getModule().isNativeAccessEnabled()) {
            return null;
        }
        try {
            return Linker.nativeLinker();
        } catch (UnsupportedOperationException unsupportedPlatform) {
            return null;
        }
    }
}
