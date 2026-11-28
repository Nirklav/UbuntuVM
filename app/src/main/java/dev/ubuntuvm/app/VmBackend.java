package dev.ubuntuvm.app;

import android.content.Context;

enum VmBackend {
    QEMU, UML;

    static VmBackend fromName(String name) {
        return BuildConfig.HAS_UML && UML.name().equals(name) ? UML : QEMU;
    }

    VmEngine create(Context context) {
        return switch (this) {
            case QEMU -> new QemuEngine(context);
            case UML -> new UmlEngine(context);
        };
    }
}
