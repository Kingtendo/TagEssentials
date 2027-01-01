// Loads TagEssentialsMod.dll into a small stand-in for the game: a Java VM, an
// OpenGL window and a render loop. Closing the panel must unload the DLL without
// taking the process down. No Minecraft client or account is involved.
//
// Usage: mod_host.exe <TagEssentialsMod.dll> <jvm.dll>
// The parent starts one child per test on its own invisible desktop, with its
// own working and temp folder, so no setting or log of the user is touched.
#include <windows.h>
#include <GL/gl.h>
#include <jni.h>

#include <atomic>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <sstream>
#include <string>

#pragma comment(lib, "gdi32.lib")
#pragma comment(lib, "opengl32.lib")
#pragma comment(lib, "user32.lib")

namespace {

constexpr UINT kPing = WM_APP;
constexpr LRESULT kPingAnswer = 77;
constexpr DWORD kChildTimeoutMs = 40000;

HWND g_window = nullptr;
WNDPROC g_previousProc = nullptr;
std::atomic<long> g_frames{ 0 };
std::atomic<bool> g_running{ true };
std::atomic<DWORD> g_swapDelayMs{ 0 };

LRESULT CALLBACK GameWndProc(HWND hwnd, UINT message, WPARAM wParam, LPARAM lParam) {
    return message == kPing ? kPingAnswer : DefWindowProcA(hwnd, message, wParam, lParam);
}

// Another program, such as an overlay, that hooks the window after the mod.
LRESULT CALLBACK OverlayWndProc(HWND hwnd, UINT message, WPARAM wParam, LPARAM lParam) {
    return CallWindowProcA(g_previousProc, hwnd, message, wParam, lParam);
}

DWORD WINAPI RenderThread(LPVOID) {
    WNDCLASSA windowClass = {};
    windowClass.style = CS_OWNDC;
    windowClass.lpfnWndProc = GameWndProc;
    windowClass.hInstance = GetModuleHandleA(nullptr);
    windowClass.lpszClassName = "ModHostGame";
    RegisterClassA(&windowClass);
    g_window = CreateWindowA("ModHostGame", "ModHostGame", WS_OVERLAPPEDWINDOW | WS_VISIBLE,
        0, 0, 640, 480, nullptr, nullptr, windowClass.hInstance, nullptr);

    HDC dc = GetDC(g_window);
    PIXELFORMATDESCRIPTOR format = {};
    format.nSize = sizeof(format);
    format.nVersion = 1;
    format.dwFlags = PFD_DRAW_TO_WINDOW | PFD_SUPPORT_OPENGL | PFD_DOUBLEBUFFER;
    format.cColorBits = 32;
    format.cDepthBits = 24;
    SetPixelFormat(dc, ChoosePixelFormat(dc, &format), &format);
    HGLRC context = wglCreateContext(dc);
    wglMakeCurrent(dc, context);

    while (g_running) {
        MSG message;
        while (PeekMessageA(&message, nullptr, 0, 0, PM_REMOVE)) DispatchMessageA(&message);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
        // The projection Minecraft uses for its GUI, which the mod waits for.
        glMatrixMode(GL_PROJECTION);
        glLoadIdentity();
        glOrtho(0, 320, 240, 0, 1000, 3000);
        SwapBuffers(dc);
        ++g_frames;
        Sleep(1);
    }
    return 0;
}

// Stands in for a driver that takes long to present a frame, so that the mod is
// unloaded while the game is inside its SwapBuffers hook.
BOOL WINAPI SlowSwapBuffers(HDC) {
    Sleep(g_swapDelayMs);
    return TRUE;
}

void InstallSlowSwap() {
    auto* target = reinterpret_cast<BYTE*>(
        GetProcAddress(GetModuleHandleA("opengl32.dll"), "wglSwapBuffers"));
    BYTE jump[14] = { 0xFF, 0x25 }; // jmp [rip+0], followed by the address
    void* destination = reinterpret_cast<void*>(&SlowSwapBuffers);
    memcpy(jump + 6, &destination, sizeof(destination));
    DWORD protection = 0;
    VirtualProtect(target, sizeof(jump), PAGE_EXECUTE_READWRITE, &protection);
    memcpy(target, jump, sizeof(jump));
    VirtualProtect(target, sizeof(jump), protection, &protection);
}

HWND FindPanel() {
    HWND panel = nullptr;
    while ((panel = FindWindowExA(nullptr, panel, "TagEssentialsGuiWnd", nullptr)) != nullptr) {
        DWORD processId = 0;
        GetWindowThreadProcessId(panel, &processId);
        if (processId == GetCurrentProcessId()) return panel;
    }
    return nullptr;
}

bool WaitForUnload(const char* moduleName, DWORD timeoutMs) {
    const ULONGLONG deadline = GetTickCount64() + timeoutMs;
    while (GetModuleHandleA(moduleName)) {
        if (GetTickCount64() >= deadline) return false;
        Sleep(5);
    }
    return true;
}

int Fail(const char* reason) {
    printf("  %s\n", reason);
    fflush(stdout);
    return 1;
}

int RunChild(const std::string& test, const char* dllPath, const char* jvmPath) {
    using CreateJavaVm = jint(JNICALL*)(JavaVM**, void**, void*);
    HMODULE jvm = LoadLibraryExA(jvmPath, nullptr, LOAD_WITH_ALTERED_SEARCH_PATH);
    if (!jvm) return Fail("jvm.dll could not be loaded");
    JavaVM* vm = nullptr;
    JNIEnv* env = nullptr;
    JavaVMOption option = {};
    option.optionString = const_cast<char*>("-Xmx64m");
    JavaVMInitArgs arguments = { JNI_VERSION_1_8, 1, &option, JNI_FALSE };
    auto createVm = reinterpret_cast<CreateJavaVm>(GetProcAddress(jvm, "JNI_CreateJavaVM"));
    if (!createVm || createVm(&vm, reinterpret_cast<void**>(&env), &arguments) != JNI_OK) {
        return Fail("the Java VM could not be started");
    }

    CreateThread(nullptr, 0, RenderThread, nullptr, 0, nullptr);
    while (g_frames < 5) Sleep(5);
    if (test == "slow-swap") InstallSlowSwap();

    const char* moduleName = strrchr(dllPath, '\\');
    moduleName = moduleName ? moduleName + 1 : dllPath;
    const int cycles = test == "reload" ? 2 : 1;
    for (int cycle = 0; cycle < cycles; ++cycle) {
        // One reference, like the launcher takes. The mod releases it itself.
        if (!LoadLibraryA(dllPath)) return Fail("the mod could not be loaded");
        HWND panel = nullptr;
        for (int i = 0; i < 1500 && !(panel = FindPanel()); ++i) Sleep(10);
        if (!panel) return Fail("the panel did not open");
        Sleep(1000);

        if (test == "overlay") {
            g_previousProc = reinterpret_cast<WNDPROC>(SetWindowLongPtrA(
                g_window, GWLP_WNDPROC, reinterpret_cast<LONG_PTR>(&OverlayWndProc)));
        }
        if (test == "slow-swap") g_swapDelayMs = 700;
        if (test == "settings") {
            // The Snaplook switch, first card of the panel. It saves the settings.
            SendMessageA(panel, WM_LBUTTONDOWN, MK_LBUTTON, MAKELPARAM(521, 104));
            SendMessageA(panel, WM_LBUTTONUP, 0, MAKELPARAM(521, 104));
        }

        PostMessageA(panel, WM_CLOSE, 0, 0);
        const bool unloaded = WaitForUnload(moduleName, test == "overlay" ? 5000 : 12000);
        g_swapDelayMs = 0;
        // The overlay still calls into the mod, so there it has to stay loaded.
        if (unloaded == (test == "overlay")) {
            return Fail(unloaded ? "unloaded although another program still uses it" : "did not unload");
        }

        Sleep(500);
        const long framesBefore = g_frames;
        Sleep(300);
        if (g_frames == framesBefore) return Fail("the game stopped rendering");
        if (SendMessageA(g_window, kPing, 0, 0) != kPingAnswer) {
            return Fail("the game window no longer answers");
        }
    }

    if (test == "settings") {
        std::ifstream saved("tool_settings.cfg");
        std::stringstream text;
        text << saved.rdbuf();
        if (text.str().find("snaplook_enabled 1") == std::string::npos) {
            return Fail("a click on a switch was not saved");
        }
        if (text.str().find("speed3_volume 0.25") == std::string::npos) {
            return Fail("a damaged line in tool_settings.cfg reset the lines after it");
        }
    }
    g_running = false;
    // Skip the VM shutdown; only the mod is under test.
    TerminateProcess(GetCurrentProcess(), 0);
    return 0;
}

bool RunTest(const char* test, const char* description, const std::string& executable,
    const std::string& dllPath, const std::string& jvmPath, HDESK desktop) {
    char tempPath[MAX_PATH] = {};
    GetTempPathA(MAX_PATH, tempPath);
    const std::string folder = std::string(tempPath) + "TagEssentialsModHost_" +
        std::to_string(GetCurrentProcessId()) + "_" + test;
    CreateDirectoryA(folder.c_str(), nullptr);
    if (strcmp(test, "settings") == 0) {
        std::ofstream(folder + "\\tool_settings.cfg") <<
            "snaplook_enabled 0\nspeed3_sound damaged\nspeed3_volume 0.25\n";
    }

    char oldTemp[MAX_PATH] = {};
    char oldTmp[MAX_PATH] = {};
    GetEnvironmentVariableA("TEMP", oldTemp, MAX_PATH);
    GetEnvironmentVariableA("TMP", oldTmp, MAX_PATH);
    SetEnvironmentVariableA("TEMP", folder.c_str());
    SetEnvironmentVariableA("TMP", folder.c_str());

    std::string command = "\"" + executable + "\" --child " + test + " \"" + dllPath + "\" \"" + jvmPath + "\"";
    char desktopName[] = "TagEssentialsModHost";
    STARTUPINFOA startup = {};
    startup.cb = sizeof(startup);
    startup.lpDesktop = desktop ? desktopName : nullptr;
    PROCESS_INFORMATION process = {};
    const BOOL started = CreateProcessA(nullptr, &command[0], nullptr, nullptr, TRUE,
        BELOW_NORMAL_PRIORITY_CLASS, nullptr, folder.c_str(), &startup, &process);
    SetEnvironmentVariableA("TEMP", oldTemp);
    SetEnvironmentVariableA("TMP", oldTmp);

    DWORD exitCode = 1;
    if (started) {
        if (WaitForSingleObject(process.hProcess, kChildTimeoutMs) != WAIT_OBJECT_0) {
            printf("  timed out\n");
            TerminateProcess(process.hProcess, 1);
            WaitForSingleObject(process.hProcess, 5000);
        }
        GetExitCodeProcess(process.hProcess, &exitCode);
        CloseHandle(process.hThread);
        CloseHandle(process.hProcess);
    }
    if (exitCode > 1) printf("  the process crashed with 0x%08lX\n", exitCode);
    printf("%s %s\n", exitCode == 0 ? "PASS" : "FAIL", description);
    fflush(stdout);
    if (exitCode == 0) {
        std::error_code ignored;
        std::filesystem::remove_all(folder, ignored);
    }
    else printf("  log: %s\\TagEssentials.log\n", folder.c_str());
    return exitCode == 0;
}

} // namespace

int main(int argc, char** argv) {
    if (argc == 5 && strcmp(argv[1], "--child") == 0) return RunChild(argv[2], argv[3], argv[4]);
    if (argc != 3) {
        printf("Usage: mod_host.exe <TagEssentialsMod.dll> <jvm.dll>\n");
        return 2;
    }

    char executable[MAX_PATH] = {};
    GetModuleFileNameA(nullptr, executable, MAX_PATH);
    HDESK desktop = CreateDesktopA("TagEssentialsModHost", nullptr, nullptr, 0, GENERIC_ALL, nullptr);
    const struct {
        const char* name;
        const char* description;
    } tests[] = {
        { "reload", "loads, unloads and loads again" },
        { "overlay", "stays loaded while another program uses its window procedure" },
        { "slow-swap", "waits for a frame that is still inside the SwapBuffers hook" },
        { "settings", "keeps the settings after a damaged line" },
    };
    int failed = 0;
    for (const auto& test : tests) {
        if (!RunTest(test.name, test.description, executable, argv[1], argv[2], desktop)) ++failed;
    }
    if (desktop) CloseDesktop(desktop);
    printf("%d failed\n", failed);
    return failed == 0 ? 0 : 1;
}
