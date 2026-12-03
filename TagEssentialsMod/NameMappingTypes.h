#pragma once

// Row types shared by the generated runtime name tables
// (LunarMappings.generated.h and OrnitheMappings.generated.h).
// Every row is keyed by the obfuscated 1.8.9 name the mod is written against.

struct ClassNameMapping {
    const char* obfuscated;
    const char* named;
};

// owner is the runtime name of the declaring class. srg is the Forge
// production member name used by Lunar's Forge profiles, or null.
struct FieldNameMapping {
    const char* owner;
    const char* obfuscated;
    const char* named;
    const char* srg;
};

// descriptor is the obfuscated method descriptor.
struct MethodNameMapping {
    const char* owner;
    const char* obfuscated;
    const char* descriptor;
    const char* named;
    const char* srg;
};
