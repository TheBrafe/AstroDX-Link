// AstroDX 2.2 Android game-thread integration.
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <sys/stat.h>
#include <unistd.h>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>
#include <chrono>
#include <cmath>
#include <time.h>

#define TAG "ADXLINK"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

// ---------------------------------------------------------------- 不透明类型

struct Il2CppDomain;
struct Il2CppAssembly;
struct Il2CppImage;
struct Il2CppClass;
struct Il2CppObject;
struct Il2CppType;
struct MethodInfo;
struct FieldInfo;
struct Il2CppException;

struct Il2CppArray {
    Il2CppObject* klass;
    void* monitor;
    void* bounds;
    uintptr_t max_length;
    void* vector[1];
};

struct Il2CppString {
    Il2CppObject* klass;
    void* monitor;
    int32_t length;
    uint16_t chars[1];
};

// ---------------------------------------------------------------- API

typedef Il2CppDomain* (*fn_domain_get)();
typedef const Il2CppAssembly** (*fn_domain_get_assemblies)(const Il2CppDomain*, size_t*);
typedef const Il2CppImage* (*fn_assembly_get_image)(const Il2CppAssembly*);
typedef Il2CppClass* (*fn_class_from_name)(const Il2CppImage*, const char*, const char*);
typedef size_t (*fn_image_get_class_count)(const Il2CppImage*);
typedef Il2CppClass* (*fn_image_get_class)(const Il2CppImage*, size_t);
typedef const char* (*fn_class_get_name)(Il2CppClass*);
typedef const char* (*fn_class_get_namespace)(Il2CppClass*);
typedef Il2CppClass* (*fn_class_get_parent)(Il2CppClass*);
typedef FieldInfo* (*fn_class_get_fields)(Il2CppClass*, void**);
typedef FieldInfo* (*fn_class_get_field_from_name)(Il2CppClass*, const char*);
typedef const MethodInfo* (*fn_class_get_methods)(Il2CppClass*, void**);
typedef const MethodInfo* (*fn_class_get_method_from_name)(Il2CppClass*, const char*, int);
typedef const char* (*fn_method_get_name)(const MethodInfo*);
typedef uint32_t (*fn_method_get_param_count)(const MethodInfo*);
typedef const Il2CppType* (*fn_method_get_param)(const MethodInfo*, uint32_t);
typedef const char* (*fn_method_get_param_name)(const MethodInfo*, uint32_t);
typedef const Il2CppType* (*fn_method_get_return_type)(const MethodInfo*);
typedef char* (*fn_type_get_name)(const Il2CppType*);
typedef const Il2CppType* (*fn_class_get_type)(Il2CppClass*);
typedef Il2CppClass* (*fn_class_from_type)(const Il2CppType*);
typedef bool (*fn_class_is_valuetype)(Il2CppClass*);
typedef const Il2CppType* (*fn_field_get_type)(FieldInfo*);
typedef const char* (*fn_field_get_name)(FieldInfo*);
typedef size_t (*fn_field_get_offset)(FieldInfo*);
typedef Il2CppObject* (*fn_runtime_invoke)(const MethodInfo*, void*, void**, Il2CppException**);
typedef Il2CppObject* (*fn_type_get_object)(const Il2CppType*);
typedef void (*fn_field_static_get_value)(FieldInfo*, void*);
typedef Il2CppObject* (*fn_string_new)(const char*);

static fn_domain_get p_domain_get;
static fn_domain_get_assemblies p_domain_get_assemblies;
static fn_assembly_get_image p_assembly_get_image;
static fn_class_from_name p_class_from_name;
static fn_image_get_class_count p_image_get_class_count;
static fn_image_get_class p_image_get_class;
static fn_class_get_name p_class_get_name;
static fn_class_get_namespace p_class_get_namespace;
static fn_class_get_parent p_class_get_parent;
static fn_class_get_fields p_class_get_fields;
static fn_class_get_field_from_name p_class_get_field_from_name;
static fn_class_get_methods p_class_get_methods;
static fn_class_get_method_from_name p_class_get_method_from_name;
static fn_method_get_name p_method_get_name;
static fn_method_get_param_count p_method_get_param_count;
static fn_method_get_param p_method_get_param;
static fn_method_get_param_name p_method_get_param_name;
static fn_method_get_return_type p_method_get_return_type;
static fn_type_get_name p_type_get_name;
static fn_string_new p_string_new;
static fn_class_get_type p_class_get_type;
static fn_class_from_type p_class_from_type;
static fn_class_is_valuetype p_class_is_valuetype;
static fn_field_get_type p_field_get_type;
static fn_field_get_name p_field_get_name;
static fn_field_get_offset p_field_get_offset;
static fn_runtime_invoke p_runtime_invoke;
static fn_type_get_object p_type_get_object;
static fn_field_static_get_value p_field_static_get_value;

static bool g_apiReady = false;
static bool g_il2cppReady = false;
static int g_state = 0;
static std::string g_outDir;
static std::string g_log;
static std::string g_launchResult = "未尝试";
static std::string m_difficulty = "master";
/* 默认只做到「选中曲目+难度」，不直接调 StartGame（会崩），最后一步交给点「开始！」 */
static bool m_startGame = false;
static bool g_libraryOpen = false;
static Il2CppObject* g_screenInstance = nullptr;
static Il2CppObject* g_canvas = nullptr;
static bool g_dumped = false;
static std::string g_lastDetail = "";

// ---------------------------------------------------------------- 基础工具

static void logLine(const char* fmt, ...) {
    char buffer[1024];
    va_list args;
    va_start(args, fmt);
    vsnprintf(buffer, sizeof(buffer), fmt, args);
    va_end(args);
    LOGI("%s", buffer);
    g_log += buffer;
    g_log += "\n";
    if (g_log.size() > 300000) g_log.erase(0, 150000);
}

static void writeFile(const std::string& name, const std::string& content) {
    if (g_outDir.empty()) return;
    std::string path = g_outDir + "/" + name;
    FILE* file = fopen(path.c_str(), "w");
    if (!file) { logLine("写不了文件 %s", path.c_str()); return; }
    fwrite(content.data(), 1, content.size(), file);
    fclose(file);
}

static std::string readFile(const std::string& name) {
    if (g_outDir.empty()) return "";
    std::string path = g_outDir + "/" + name;
    FILE* file = fopen(path.c_str(), "rb");
    if (!file) return "";
    std::string data;
    char buffer[4096];
    size_t read;
    while ((read = fread(buffer, 1, sizeof(buffer), file)) > 0) data.append(buffer, read);
    fclose(file);
    return data;
}

static bool empty(const char* s) { return s == nullptr || s[0] == '\0'; }

// ---------------------------------------------------------------- 内存可读校验
//
// 之前直接在模拟器的 ARM 翻译层里解引用「猜出来的指针」，踩到垃圾地址就整包闪退。
// 现在凡是要读的地址先对着 /proc/self/maps 里的可读段核对一遍，读不到就当没有。

struct MemRange { uintptr_t start; uintptr_t end; };

static std::vector<MemRange> g_ranges;
static long long g_rangesAt = 0;

static long long nowMs() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

/** 墙钟时间（和 Java 的 System.currentTimeMillis 同一基准） */
static long long epochMs() {
    struct timespec ts{};
    clock_gettime(CLOCK_REALTIME, &ts);
    return (long long) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static void loadRanges() {
    g_ranges.clear();
    g_rangesAt = nowMs();
    FILE* file = fopen("/proc/self/maps", "r");
    if (!file) return;
    char line[512];
    while (fgets(line, sizeof(line), file)) {
        unsigned long long start = 0, end = 0;
        char perms[8] = {0};
        if (sscanf(line, "%llx-%llx %7s", &start, &end, perms) == 3 && perms[0] == 'r') {
            g_ranges.push_back({(uintptr_t) start, (uintptr_t) end});
        }
    }
    fclose(file);
}

static bool isReadable(const void* pointer, size_t length) {
    if (!pointer) return false;
    uintptr_t from = (uintptr_t) pointer;
    uintptr_t to = from + length;
    if (to < from) return false;
    if (g_ranges.empty() || nowMs() - g_rangesAt > 5000) loadRanges();
    for (const MemRange& range : g_ranges) {
        if (from >= range.start && to <= range.end) return true;
    }
    return false;
}

static bool fileExists(const std::string& name) {
    if (g_outDir.empty()) return false;
    struct stat info{};
    return stat((g_outDir + "/" + name).c_str(), &info) == 0;
}

static std::string typeName(const Il2CppType* type) {
    if (!type || !p_type_get_name) return "?";
    // 注意：il2cpp_type_get_name 返回的是 il2cpp 自己分配的内存。
    // 不能在模拟器的 ARM 翻译层里用 free() 还回去（堆不一致会直接 SIGABRT），
    // 这里选择不释放 —— 调用次数很少，泄漏可以忽略。
    const char* name = p_type_get_name(type);
    return name ? std::string(name) : "?";
}

static std::string className(Il2CppClass* klass) {
    if (!klass || (uintptr_t) klass < 0x1000 || !p_class_get_name) return "?";
    const char* ns = p_class_get_namespace(klass);
    const char* name = p_class_get_name(klass);
    std::string full;
    if (!empty(ns)) { full += ns; full += "."; }
    full += empty(name) ? "?" : name;
    return full;
}

static bool startsWith(const std::string& text, const std::string& head) {
    return text.size() >= head.size() && text.compare(0, head.size(), head) == 0;
}

static bool endsWith(const std::string& text, const std::string& tail) {
    return text.size() >= tail.size() && text.compare(text.size() - tail.size(), tail.size(), tail) == 0;
}

/** 只保留 ASCII 字母数字并转小写：绕开 UTF-16 → UTF-8 时非 ASCII 变 "?" 的问题 */
static std::string asciiKey(const std::string& text) {
    std::string out;
    out.reserve(text.size());
    for (size_t i = 0; i < text.size(); i++) {
        unsigned char c = (unsigned char) text[i];
        if (c >= 'A' && c <= 'Z') out += (char) (c - 'A' + 'a');
        else if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) out += (char) c;
    }
    return out;
}

static std::string lower(std::string text) {
    for (char& c : text) c = (char) tolower((unsigned char) c);
    return text;
}

static std::string readManagedString(Il2CppObject* object) {
    if (!object) return "";
    Il2CppString* text = (Il2CppString*) object;
    if (text->length < 0 || text->length > 8192) return "<bad>";
    std::string out;
    for (int i = 0; i < text->length; i++) {
        uint16_t ch = text->chars[i];
        out += (ch < 128) ? (char) ch : '?';
    }
    return out;
}

// ---------------------------------------------------------------- 类型查找

struct Images {
    std::vector<const Il2CppImage*> all;
};

static Images allImages() {
    Images images;
    if (!p_domain_get) return images;
    Il2CppDomain* domain = p_domain_get();
    if (!domain) return images;
    size_t count = 0;
    const Il2CppAssembly** assemblies = p_domain_get_assemblies(domain, &count);
    if (!assemblies) return images;
    for (size_t i = 0; i < count; i++) {
        const Il2CppImage* image = p_assembly_get_image(assemblies[i]);
        if (image) images.all.push_back(image);
    }
    return images;
}

/** 用 class_from_name 精确查（最稳，不依赖枚举接口） */
static Il2CppClass* findClass(const std::string& fullName) {
    size_t dot = fullName.rfind('.');
    std::string ns = dot == std::string::npos ? "" : fullName.substr(0, dot);
    std::string name = dot == std::string::npos ? fullName : fullName.substr(dot + 1);
    if (!p_class_from_name) return nullptr;
    for (const Il2CppImage* image : allImages().all) {
        Il2CppClass* klass = p_class_from_name(image, ns.c_str(), name.c_str());
        if (klass) return klass;
    }
    return nullptr;
}

/** 名字后缀匹配（版本改名时兜底） */
static Il2CppClass* findClassLike(const std::string& needle) {
    if (!p_image_get_class || !p_image_get_class_count) return nullptr;
    for (const Il2CppImage* image : allImages().all) {
        size_t count = p_image_get_class_count(image);
        for (size_t i = 0; i < count; i++) {
            Il2CppClass* klass = p_image_get_class(image, i);
            if (!klass) continue;
            std::string full = className(klass);
            if (full.find(needle) != std::string::npos) return klass;
        }
    }
    return nullptr;
}

// ---------------------------------------------------------------- 结构导出

static std::string describeClass(Il2CppClass* klass) {
    std::string out = "class " + className(klass);
    Il2CppClass* parent = p_class_get_parent(klass);
    if (parent) out += " : " + className(parent);
    out += "\n";

    bool isEnum = false;
    if (parent && p_class_get_name(parent)) {
        std::string parentName = className(parent);
        isEnum = parentName == "System.Enum";
    }
    if (p_class_get_fields) {
        // 自己的字段 + 父类字段（GridView / ScrollViewItem 这些基类里才是真正的数据入口）
        Il2CppClass* cursor = klass;
        int guard = 0;
        while (cursor && guard++ < 5) {
            if (!isReadable(cursor, 0x40)) break;
            if (cursor != klass) out += "  -- 继承自 " + className(cursor) + "\n";
            void* iter = nullptr;
            FieldInfo* field;
            while ((field = p_class_get_fields(cursor, &iter)) != nullptr) {
                const char* fname = p_field_get_name(field);
                out += "  F ";
                out += empty(fname) ? "?" : fname;
                out += " : ";
                out += typeName(p_field_get_type(field));
                if (isEnum && !empty(fname) && strcmp(fname, "value__") != 0 && p_field_static_get_value) {
                    int32_t value = 0;
                    p_field_static_get_value(field, &value);
                    out += " = " + std::to_string(value);
                }
                out += "\n";
            }
            cursor = p_class_get_parent(cursor);
        }
    }

    if (p_class_get_methods) {
        void* iter = nullptr;
        const MethodInfo* method;
        while ((method = p_class_get_methods(klass, &iter)) != nullptr) {
            const char* name = p_method_get_name(method);
            if (!name || strcmp(name, ".ctor") == 0) continue;
            out += "  M ";
            out += name;
            out += "(";
            uint32_t params = p_method_get_param_count(method);
            for (uint32_t i = 0; i < params; i++) {
                if (i) out += ", ";
                if (p_method_get_param_name) {
                    const char* pname = p_method_get_param_name(method, i);
                    if (!empty(pname)) { out += pname; out += ":"; }
                }
                out += typeName(p_method_get_param(method, i));
            }
            out += ") -> ";
            out += typeName(p_method_get_return_type(method));
            out += "\n";
        }
    }
    return out;
}

static void dumpStructs() {
    std::string out = "# ADX Link il2cpp 结构导出\n";
    out += "# 只导出「要用到的那几个类 + 它们的父类」，不扫全程序集（扫全量会在个别类上崩）\n\n";

    // 名字必须精确；泛型类用反引号形式
    const char* names[] = {
            "AstroDX.Hub.LevelSelection.LevelSelectionScreen",
            "AstroDX.Hub.LevelSelection.Library.LevelGrid",
            "AstroDX.Hub.LevelSelection.Library.LevelItem",
            "AstroDX.Hub.LevelSelection.DifficultySelection.DifficultyList",
            "AstroDX.Hub.LevelSelection.DifficultySelection.DifficultyItem",
            "AstroDX.Hub.Components.ActionButton",
            "AstroDX.Hub.Home.HomeScreen",
            "AstroDX.UI.Management.Screen",
            "AstroDX.Cache.Difficulty",
            "UnityEngine.UI.Button",
            "UnityEngine.Events.UnityEvent",
    };

    int classes = 0;
    for (const char* name : names) {
        Il2CppClass* klass = findClass(name);
        if (!klass) {
            // 泛型 / 嵌套类名不完全一样时退一步按名字模糊找
            std::string simple = std::string(name);
            size_t dot = simple.rfind('.');
            if (dot != std::string::npos) simple = simple.substr(dot + 1);
            klass = findClassLike(simple);
        }
        if (!klass) { out += "// 找不到 " + std::string(name) + "\n\n"; continue; }
        // 自己的字段/方法 + 一级级父类（GridView、ScrollViewItem 这些基类里才是数据入口）
        Il2CppClass* cursor = klass;
        int guard = 0;
        while (cursor && guard++ < 5) {
            if (!isReadable(cursor, 0x40)) break;
            out += describeClass(cursor);
            out += "\n";
            classes++;
            cursor = p_class_get_parent(cursor);
        }
    }
    writeFile("adxlink-structs.txt", out);
    logLine("结构导出完成：%d 个类型，%lu 字节", classes, (unsigned long) out.size());
}

// ---------------------------------------------------------------- 运行时实例

static Il2CppArray* findObjectsOfType(Il2CppClass* klass) {
    Il2CppClass* objectClass = findClass("UnityEngine.Object");
    if (!objectClass) { logLine("找不到 UnityEngine.Object"); return nullptr; }
    if (!p_class_get_method_from_name) return nullptr;
    const MethodInfo* method = p_class_get_method_from_name(objectClass, "FindObjectsOfType", 1);
    if (!method) { logLine("找不到 FindObjectsOfType(Type)"); return nullptr; }
    void* args[1];
    args[0] = p_type_get_object(p_class_get_type(klass));
    Il2CppException* exception = nullptr;
    Il2CppObject* result = p_runtime_invoke(method, nullptr, args, &exception);
    if (exception) { logLine("FindObjectsOfType 抛异常"); return nullptr; }
    return (Il2CppArray*) result;
}

// ---------------------------------------------------------------- 场景探测
//
// 只做一件事：判断 ADX 现在是不是停在主界面（HomeScreen 可见）。
// 大厅的「联机」入口只在主界面出现，进游戏后自动收起，免得挡判定。
// 这里全部走 il2cpp 官方接口 + 读前地址校验，不猜字段偏移。

static int intFromInvoke(void* result) {
    if (!result) return 0;
    // 装箱的返回值：klass + monitor 之后才是值
    Il2CppClass* klass = *(Il2CppClass**) result;
    if (isReadable(klass, 0x20) && p_class_get_name) {
        const char* name = p_class_get_name(klass);
        if (name && strcmp(name, "Int32") == 0) return *(int*) ((unsigned char*) result + 0x10);
    }
    return *(int*) result;
}

static bool boolFromInvoke(void* result) {
    if (!result || !isReadable(result, 0x18)) return false;
    Il2CppClass* klass = *(Il2CppClass**) result;
    if (isReadable(klass, 0x20) && p_class_get_name) {
        const char* name = p_class_get_name(klass);
        if (name && strcmp(name, "Boolean") == 0) {
            // 装箱过的返回值：klass + monitor 之后才是值
            return *(bool*) ((unsigned char*) result + 2 * sizeof(void*)) != 0;
        }
        // 非装箱：直接就是返回值缓冲
        return *(bool*) result != 0;
    }
    return false;
}

static const MethodInfo* g_getGameObject = nullptr;
static const MethodInfo* g_getActive = nullptr;

static void resolveActiveApi() {
    if (!g_getGameObject) {
        Il2CppClass* component = findClass("UnityEngine.Component");
        if (component) g_getGameObject = p_class_get_method_from_name(component, "get_gameObject", 0);
    }
    if (!g_getActive) {
        Il2CppClass* gameObject = findClass("UnityEngine.GameObject");
        if (gameObject) g_getActive = p_class_get_method_from_name(gameObject, "get_activeInHierarchy", 0);
    }
}

/** 这个 Component 所在的 GameObject 现在是不是激活状态（读不到就当 false） */
/**
 * Unity 对象是不是已经被销毁了。
 * UnityEngine.Object 的 m_CachedPtr 在销毁后会变成 null —— 这是纯读，不用调任何方法。
 * 曲库单例在打歌时可能就是这种「壳还在、原生对象没了」的状态，碰它会把主线程拖死。
 */
static bool looksDestroyed(Il2CppObject* object) {
    if (!object || !isReadable(object, 0x18)) return true;
    void* cached = *(void**) ((unsigned char*) object + 2 * sizeof(void*));
    return cached == nullptr || !isReadable(cached, 0x10);
}

static bool isActiveInHierarchy(Il2CppObject* component) {
    resolveActiveApi();
    if (!component || !g_getGameObject || !g_getActive) return false;
    if (!isReadable(component, 0x10) || looksDestroyed(component)) return false;
    Il2CppException* exception = nullptr;
    Il2CppObject* gameObject = p_runtime_invoke(g_getGameObject, component, nullptr, &exception);
    if (exception || !isReadable(gameObject, 0x10)) return false;
    exception = nullptr;
    void* activeResult = p_runtime_invoke(g_getActive, gameObject, nullptr, &exception);
    if (exception) return false;
    return boolFromInvoke(activeResult);
}

/** 1 = 主界面，0 = 别的界面（曲库/游戏内），-1 = 还判断不了 */
static int probeScene(std::string& detail) {
    static Il2CppClass* homeClass = nullptr;
    static const MethodInfo* findAll = nullptr;

    if (!homeClass) homeClass = findClass("AstroDX.Hub.Home.HomeScreen");
    if (!homeClass) { detail = "no_class"; return -1; }

    if (!findAll) {
        Il2CppClass* resources = findClass("UnityEngine.Resources");
        if (resources) findAll = p_class_get_method_from_name(resources, "FindObjectsOfTypeAll", 1);
    }
    if (!findAll) { detail = "no_findall"; return -1; }

    resolveActiveApi();
    if (!g_getGameObject) { detail = "no_gameobject"; return -1; }
    if (!g_getActive) { detail = "no_active"; return -1; }

    Il2CppException* exception = nullptr;
    void* args[1] = {p_type_get_object(p_class_get_type(homeClass))};
    Il2CppObject* result = p_runtime_invoke(findAll, nullptr, args, &exception);
    if (exception || !result || !isReadable(result, 0x20)) { detail = "invoke_fail"; return -1; }

    Il2CppArray* array = (Il2CppArray*) result;
    uintptr_t length = array->max_length;
    if (length > 64 || !isReadable(result, 0x20 + length * sizeof(void*))) {
        detail = "bad_array";
        return -1;
    }

    int total = 0;
    int active = 0;
    for (uintptr_t i = 0; i < length; i++) {
        Il2CppObject* item = (Il2CppObject*) array->vector[i];
        if (!isReadable(item, 0x10)) continue;
        total++;
        if (isActiveInHierarchy(item)) active++;
    }

    detail = "n=" + std::to_string(total) + ",active=" + std::to_string(active);
    if (total == 0) return 0;
    return active > 0 ? 1 : 0;
}

static std::string describeValue(Il2CppObject* object, FieldInfo* field) {
    const Il2CppType* type = p_field_get_type(field);
    std::string tn = typeName(type);
    size_t offset = p_field_get_offset(field);
    if (offset == (size_t) -1) return "<static>";
    unsigned char* base = (unsigned char*) object + offset;

    if (tn == "System.String") {
        Il2CppObject* str = *(Il2CppObject**) base;
        return str ? ("\"" + readManagedString(str) + "\"") : "null";
    }
    if (tn == "System.Int32") { char b[32]; snprintf(b, sizeof(b), "%d", *(int32_t*) base); return b; }
    if (tn == "System.Single") { char b[32]; snprintf(b, sizeof(b), "%.3f", *(float*) base); return b; }
    if (tn == "System.Boolean") return *(bool*) base ? "true" : "false";

    // 值类型（struct / Nullable / Color / PlayStats …）是内联存储的，
    // 当成指针去读会是垃圾地址 —— 直接跳过，避免段错误
    if (p_class_from_type) {
        Il2CppClass* declared = p_class_from_type(type);
        if (declared && p_class_is_valuetype && p_class_is_valuetype(declared)) {
            return "<" + tn + ">";
        }
    }

    Il2CppObject* value = *(Il2CppObject**) base;
    if (!value || (uintptr_t) value < 0x1000) return "null";
    Il2CppClass* valueClass = *(Il2CppClass**) value;
    if (!valueClass || (uintptr_t) valueClass < 0x1000) return "<obj?>";
    std::string cls = className(valueClass);
    if (cls == "System.String") return "\"" + readManagedString(value) + "\"";
    return "<" + cls + ">";
}

static void dumpInstanceGraph(Il2CppClass* klass, Il2CppObject* object, const char* fileName) {
    std::string out = "# " + className(klass) + " 运行时实例\n\n";
    if (!object) {
        out += "没有实例（界面没打开？）\n";
        writeFile(fileName, out);
        return;
    }

    for (int i = 0; i < 1; i++) {
        if (!object) continue;
        out += "## 实例 @" + std::to_string((uintptr_t) object) + "\n";
        Il2CppClass* cursor = *(Il2CppClass**) object;
        int guard = 0;
        while (cursor && guard++ < 5) {
            if (p_class_get_fields) {
                void* iter = nullptr;
                FieldInfo* field;
                while ((field = p_class_get_fields(cursor, &iter)) != nullptr) {
                    const char* fname = p_field_get_name(field);
                    if (empty(fname)) continue;
                    out += "  " + std::string(fname) + " : " + typeName(p_field_get_type(field))
                            + " = " + describeValue(object, field) + "\n";
                }
            }
            cursor = p_class_get_parent(cursor);
        }
        out += "\n";
    }
    writeFile(fileName, out);
    logLine("实例图已写入 %s", fileName);
}

// 曲库对象：选曲界面里有个 Library 字段，里面应该是 Level 列表
static void dumpLibrary(Il2CppObject* screenInstance, Il2CppClass* screenClass, const char* fileName) {
    std::string out = "# 曲库对象（用于确定「怎么指定某一首」）\n\n";
    if (!p_class_get_fields) { writeFile(fileName, out + "没有字段迭代接口\n"); return; }

    Il2CppObject* library = nullptr;
    std::string libraryType;
    Il2CppClass* cursor = screenClass;
    int guard = 0;
    while (cursor && guard++ < 5 && !library) {
        void* iter = nullptr;
        FieldInfo* field;
        while ((field = p_class_get_fields(cursor, &iter)) != nullptr) {
            const char* fname = p_field_get_name(field);
            if (empty(fname)) continue;
            std::string tn = typeName(p_field_get_type(field));
            if (tn.find("Library") == std::string::npos) continue;
            size_t offset = p_field_get_offset(field);
            if (offset == (size_t) -1) continue;
            Il2CppObject* value = *(Il2CppObject**) ((unsigned char*) screenInstance + offset);
            out += std::string("字段 ") + fname + " : " + tn + " -> " + (value ? "有实例" : "null") + "\n";
            if (value) { library = value; libraryType = tn; }
        }
        cursor = p_class_get_parent(cursor);
    }

    if (!library) {
        writeFile(fileName, out + "\n没找到 Library 实例\n");
        logLine("曲库里没找到 Library 实例");
        return;
    }

    Il2CppClass* libraryClass = *(Il2CppClass**) library;
    out += "\nLibrary 实际类型：" + className(libraryClass) + "\n";

    // 在 Library 上找列表字段
    Il2CppClass* libCursor = libraryClass;
    int libGuard = 0;
    while (libCursor && libGuard++ < 5) {
        void* iter = nullptr;
        FieldInfo* field;
        while ((field = p_class_get_fields(libCursor, &iter)) != nullptr) {
            const char* fname = p_field_get_name(field);
            if (empty(fname)) continue;
            std::string tn = typeName(p_field_get_type(field));
            out += std::string("  ") + fname + " : " + tn + " = "
                    + describeValue(library, field) + "\n";

            if (tn.find("List`1") == std::string::npos) continue;
            size_t offset = p_field_get_offset(field);
            if (offset == (size_t) -1) continue;
            Il2CppObject* list = *(Il2CppObject**) ((unsigned char*) library + offset);
            if (!list) continue;
            Il2CppClass* listClass = *(Il2CppClass**) list;
            FieldInfo* itemsField = p_class_get_field_from_name
                    ? p_class_get_field_from_name(listClass, "_items") : nullptr;
            FieldInfo* sizeField = p_class_get_field_from_name
                    ? p_class_get_field_from_name(listClass, "_size") : nullptr;
            if (!itemsField || !sizeField) continue;
            Il2CppArray* items = *(Il2CppArray**) ((unsigned char*) list + p_field_get_offset(itemsField));
            int32_t size = *(int32_t*) ((unsigned char*) list + p_field_get_offset(sizeField));
            out += "    列表长度：" + std::to_string(size) + "\n";
            if (!items) continue;
            for (int32_t i = 0; i < size && i < 3; i++) {
                Il2CppObject* level = (Il2CppObject*) items->vector[i];
                if (!level) { out += "    [" + std::to_string(i) + "] null\n"; continue; }
                Il2CppClass* levelClass = *(Il2CppClass**) level;
                out += "    [" + std::to_string(i) + "] " + className(levelClass) + "\n";
                Il2CppClass* levelCursor = levelClass;
                int levelGuard = 0;
                while (levelCursor && levelGuard++ < 4) {
                    void* levelIter = nullptr;
                    FieldInfo* levelField;
                    while ((levelField = p_class_get_fields(levelCursor, &levelIter)) != nullptr) {
                        const char* lf = p_field_get_name(levelField);
                        if (empty(lf)) continue;
                        std::string value = describeValue(level, levelField);
                        out += "        " + std::string(lf) + " = " + value + "\n";
                    }
                    levelCursor = p_class_get_parent(levelCursor);
                }
            }
        }
        libCursor = p_class_get_parent(libCursor);
    }
    writeFile(fileName, out);
    logLine("曲库结构已写入 %s", fileName);
}

// ---------------------------------------------------------------- 开谱

static Il2CppObject* callStaticObject(const char* classFullName, const char* method, int argc, void** argv) {
    Il2CppClass* klass = findClass(classFullName);
    if (!klass) { logLine("找不到类 %s", classFullName); return nullptr; }
    const MethodInfo* m = p_class_get_method_from_name(klass, method, argc);
    if (!m) { logLine("找不到方法 %s.%s(%d)", classFullName, method, argc); return nullptr; }
    Il2CppException* exc = nullptr;
    Il2CppObject* result = p_runtime_invoke(m, nullptr, argv, &exc);
    if (exc) { logLine("%s.%s 抛异常", classFullName, method); return nullptr; }
    return result;
}

static Il2CppObject* readFieldObject(Il2CppObject* object, const char* fieldName) {
    if (!object) return nullptr;
    Il2CppClass* klass = *(Il2CppClass**) object;
    FieldInfo* field = p_class_get_field_from_name ? p_class_get_field_from_name(klass, fieldName) : nullptr;
    if (!field) {
        // 字段可能在父类上
        Il2CppClass* parent = p_class_get_parent(klass);
        int guard = 0;
        while (!field && parent && guard++ < 5) {
            field = p_class_get_field_from_name ? p_class_get_field_from_name(parent, fieldName) : nullptr;
            parent = p_class_get_parent(parent);
        }
    }
    if (!field) return nullptr;
    size_t offset = p_field_get_offset(field);
    if (offset == (size_t) -1) return nullptr;
    return *(Il2CppObject**) ((unsigned char*) object + offset);
}

/** 依次尝试多个字段名，命中哪个记在 hit 里 */
static Il2CppObject* readFieldAny(Il2CppObject* object, const char* const* names, int count, const char** hit) {
    for (int i = 0; i < count; i++) {
        Il2CppObject* value = readFieldObject(object, names[i]);
        if (value) {
            if (hit) *hit = names[i];
            return value;
        }
    }
    return nullptr;
}

static std::string readStringAny(Il2CppObject* object, const char* const* names, int count, const char** hit) {
    Il2CppObject* value = readFieldAny(object, names, count, hit);
    return value ? readManagedString(value) : "";
}

/** 难度的「别名」（ADX 把它当难度名用，比如 MASTER / Re:MASTER） */
static std::string difficultyAlias(Il2CppObject* difficulty) {
    if (!difficulty || !isReadable(difficulty, 0x10)) return "";
    static const char* names[] = {"<AliasRaw>k__BackingField", "AliasRaw", "_alias"};
    return lower(readStringAny(difficulty, names, 3, nullptr));
}

/** 难度的 ID（1=Basic … 5=Re:Master 这一套） */
static int difficultyId(Il2CppObject* difficulty) {
    if (!difficulty || !isReadable(difficulty, 0x10)) return -1;
    FieldInfo* field = p_class_get_field_from_name
            ? p_class_get_field_from_name(*(Il2CppClass**) difficulty, "<ID>k__BackingField") : nullptr;
    if (!field) return -1;
    size_t offset = p_field_get_offset(field);
    if (offset == (size_t) -1 || !isReadable((unsigned char*) difficulty + offset, 4)) return -1;
    return *(int32_t*) ((unsigned char*) difficulty + offset);
}

/** 难度对象上显示出来的等级数字（"12+" 之类） */
static std::string difficultyValueText(Il2CppObject* difficulty) {
    if (!difficulty || !isReadable(difficulty, 0x10)) return "";
    static const char* names[] = {"<Value>k__BackingField", "value"};
    return readStringAny(difficulty, names, 2, nullptr);
}

/** 难度名 → ADX 的难度 ID（1/2=Basic 3=Advanced 4=Expert 5=Master 6+=Re:Master） */
static int difficultyIdForName(const std::string& want) {
    if (want.find("remaster") != std::string::npos
            || want.find("re:master") != std::string::npos
            || want.find("purple") != std::string::npos
            || want.find("utage") != std::string::npos) return 6;
    if (want.find("basic") != std::string::npos || want.find("easy") != std::string::npos) return 2;
    if (want.find("advanced") != std::string::npos) return 3;
    if (want.find("expert") != std::string::npos) return 4;
    if (want.find("master") != std::string::npos) return 5;
    return -1;
}

/** 从 Level 的 List<Difficulty> 里按难度名挑一个（basic/advanced/expert/master/remaster） */
static Il2CppObject* pickDifficulty(Il2CppObject* level, const std::string& want) {
    Il2CppObject* list = readFieldObject(level, "<Difficulties>k__BackingField");
    if (!list) { logLine("Level 上找不到 Difficulties"); return nullptr; }
    Il2CppClass* listClass = *(Il2CppClass**) list;
    FieldInfo* itemsField = p_class_get_field_from_name ? p_class_get_field_from_name(listClass, "_items") : nullptr;
    FieldInfo* sizeField = p_class_get_field_from_name ? p_class_get_field_from_name(listClass, "_size") : nullptr;
    if (!itemsField || !sizeField) { logLine("List 结构不对"); return nullptr; }
    Il2CppArray* items = *(Il2CppArray**) ((unsigned char*) list + p_field_get_offset(itemsField));
    int32_t size = *(int32_t*) ((unsigned char*) list + p_field_get_offset(sizeField));
    if (!items || size <= 0) { logLine("难度列表是空的"); return nullptr; }

    if (want == "utage") {
        for (int32_t i = 0; i < size; ++i) {
            auto* difficulty = static_cast<Il2CppObject*>(items->vector[i]);
            if (difficultyId(difficulty) == 7) return difficulty;
        }
        if (size == 1) return static_cast<Il2CppObject*>(items->vector[0]);
        return nullptr;
    }

    // 1. 先按 ADX 自己的难度 ID 匹配（最可靠：AliasRaw 大多时候是空的）
    //    谱面有 id=1 的那一档 = 从 1 起算，整张表往前挪一位
    int base = 2;
    for (int32_t i = 0; i < size; i++) {
        if (difficultyId((Il2CppObject*) items->vector[i]) == 1) { base = 1; break; }
    }
    int target = difficultyIdForName(want);
    if (target < 0) return nullptr;
    target += base - 2;
    for (int32_t index = 0; index < size; ++index) {
        auto* difficulty = static_cast<Il2CppObject*>(items->vector[index]);
        int id = difficultyId(difficulty);
        if (id == target || (target == base + 4 && id >= target)) return difficulty;
    }
    return nullptr;
}

/** 在 DataLibrary.LevelMetadata（ConcurrentDictionary<string, Level>）里按标题找 Level */
static Il2CppObject* findLevelByFolder(const std::string& folder) {
    Il2CppObject* library = callStaticObject("AstroDX.Cache.DataLibrary", "get_Instance", 0, nullptr);
    if (!library) { logLine("DataLibrary.Instance 为空"); return nullptr; }

    Il2CppClass* libraryClass = *(Il2CppClass**) library;
    FieldInfo* metadataField = p_class_get_field_from_name
            ? p_class_get_field_from_name(libraryClass, "<LevelMetadata>k__BackingField") : nullptr;
    if (!metadataField) { logLine("找不到 LevelMetadata 字段"); return nullptr; }
    Il2CppObject* dictionary = *(Il2CppObject**) ((unsigned char*) library + p_field_get_offset(metadataField));
    if (!dictionary) { logLine("LevelMetadata 是 null"); return nullptr; }

    Il2CppClass* dictClass = *(Il2CppClass**) dictionary;
    FieldInfo* tablesField = p_class_get_field_from_name ? p_class_get_field_from_name(dictClass, "_tables") : nullptr;
    if (!tablesField) { logLine("字典没有 _tables（结构变了）"); return nullptr; }
    Il2CppObject* tables = *(Il2CppObject**) ((unsigned char*) dictionary + p_field_get_offset(tablesField));
    if (!tables) { logLine("_tables 是 null"); return nullptr; }

    Il2CppClass* tablesClass = *(Il2CppClass**) tables;
    FieldInfo* bucketsField = p_class_get_field_from_name ? p_class_get_field_from_name(tablesClass, "_buckets") : nullptr;
    if (!bucketsField) { logLine("Tables 没有 _buckets"); return nullptr; }
    Il2CppArray* buckets = *(Il2CppArray**) ((unsigned char*) tables + p_field_get_offset(bucketsField));
    if (!buckets) { logLine("_buckets 是 null"); return nullptr; }

    static bool dumpedNode = false;
    if (!dumpedNode) {
        dumpedNode = true;
        Il2CppClass* nodeClass = nullptr;
        for (uintptr_t i = 0; i < buckets->max_length && !nodeClass; i++) {
            Il2CppObject* node = (Il2CppObject*) buckets->vector[i];
            if (node && isReadable(node, 0x10)) nodeClass = *(Il2CppClass**) node;
        }
        if (nodeClass) logLine("节点结构：\n%s", describeClass(nodeClass).c_str());
    }

    std::string wanted = folder;
    int visited = 0;
    Il2CppObject* found = nullptr;
    for (uintptr_t i = 0; i < buckets->max_length && !found; i++) {
        Il2CppObject* node = (Il2CppObject*) buckets->vector[i];
        int guard = 0;
        while (node && guard++ < 64) {
            visited++;
            static const char* kValueNames[] = {"<Value>k__BackingField", "_value", "value"};
            const char* valueHit = nullptr;
            Il2CppObject* value = readFieldAny(node, kValueNames, 3, &valueHit);
            if (value) {
                static const char* pathField[] = {"relativePath"};
                std::string path = readStringAny(value, pathField, 1, nullptr);
                size_t slash = path.find_last_of("/\\");
                if (slash != std::string::npos) path.erase(0, slash + 1);
                if (path == wanted) { found = value; break; }
            } else if (visited <= 12) {
                logLine("  节点[%d] 没有 value 字段", visited);
            }
            static const char* kNextNames[] = {"_next", "next"};
            node = readFieldAny(node, kNextNames, 2, nullptr);
        }
    }
    logLine("在 %d 个曲目里 %s：" , visited, found ? "找到了" : "没找到");
    return found;
}

/**
 * 拿选曲界面实例。
 *
 * 只用静态 Instance —— 它是普通字段读取，任何时候都安全。
 * 不再用 Resources.FindObjectsOfTypeAll：在 Unity 还在加载资源的阶段调它会把游戏带崩，
 * 而且实测选曲界面自己缓存了单例，没必要兜底。
 */
static Il2CppObject* findActiveScreen() {
    const char* name = "AstroDX.Hub.LevelSelection.LevelSelectionScreen";
    Il2CppObject* instance = callStaticObject(name, "get_Instance", 0, nullptr);
    if (!instance) return nullptr;
    if (!isReadable(instance, 0x10) || !isReadable(*(void**) instance, 0x20)) {
        logLine("选曲界面实例指针不可读：%p", instance);
        return nullptr;
    }
    if (looksDestroyed(instance)) {
        static bool once = false;
        if (!once) { once = true; logLine("选曲界面实例已销毁（壳还在），先不碰它"); }
        return nullptr;
    }
    return instance;
}

/**
 * 曲库列表真的把卡片铺出来了没有？
 *
 * Select(difficulty) 内部会去读「当前选中的那一项」；列表还没加载完就调它，
 * 游戏会直接段错误（实测雷电冷启动时偶发）。所以先看 levelGrid 底下有没有子节点。
 */
static int g_gridChildren = -1;
static uint64_t g_gridAt = 0;

static bool libraryReady(Il2CppObject* screen) {
    Il2CppObject* grid = readFieldObject(screen, "levelGrid");
    g_canvas = readFieldObject(screen, "canvas");
    if (!grid) return false;
    static const MethodInfo* getTransform = nullptr;
    static const MethodInfo* getChildCount = nullptr;
    if (!getTransform) {
        Il2CppClass* component = findClass("UnityEngine.Component");
        if (component) getTransform = p_class_get_method_from_name(component, "get_transform", 0);
    }
    if (!getChildCount) {
        Il2CppClass* transform = findClass("UnityEngine.Transform");
        if (transform) getChildCount = p_class_get_method_from_name(transform, "get_childCount", 0);
    }
    if (!getTransform || !getChildCount) return true;   // 查不了就别拦着
    Il2CppException* exception = nullptr;
    Il2CppObject* transform = p_runtime_invoke(getTransform, grid, nullptr, &exception);
    if (exception || !transform) return false;
    exception = nullptr;
    void* count = p_runtime_invoke(getChildCount, transform, nullptr, &exception);
    if (exception || !count) return false;
    int children = intFromInvoke(count);
    if (children <= 0) { g_gridChildren = children; g_gridAt = 0; return false; }

    // 光有子节点还不够：列表还在铺/还在重排的时候调 Select 一样会崩。
    // 要求「相邻两次看到的卡片数一样，而且隔了 500ms」，说明已经铺完了。
    uint64_t now = (uint64_t) std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count();
    bool stable = children == g_gridChildren && g_gridAt > 0 && now - g_gridAt >= 500;
    g_gridChildren = children;
    g_gridAt = now;
    return stable;
}

/** 把对象的字段（含父类）逐条写进 out */
static void dumpFields(Il2CppObject* object, int maxClasses, std::string& out) {
    if (!object || !isReadable(object, 0x10) || !p_class_get_fields) return;
    Il2CppClass* cursor = *(Il2CppClass**) object;
    int guard = 0;
    while (cursor && guard++ < maxClasses) {
        if (guard > 1) out += "   -- 继承自 " + className(cursor) + "\n";
        void* iter = nullptr;
        FieldInfo* field;
        while ((field = p_class_get_fields(cursor, &iter)) != nullptr) {
            const char* fname = p_field_get_name(field);
            if (empty(fname)) continue;
            out += "   " + std::string(fname) + " : " + typeName(p_field_get_type(field))
                    + " = " + describeValue(object, field) + "\n";
        }
        cursor = p_class_get_parent(cursor);
    }
}

/** 这个 GameObject 身上挂了哪些组件（只列类名） */
static std::string componentNames(Il2CppObject* gameObject) {
    std::string out;
    static Il2CppClass* componentClass = nullptr;
    static const MethodInfo* getComponents = nullptr;
    if (!componentClass) componentClass = findClass("UnityEngine.Component");
    if (!componentClass) return "no_component_class";
    if (!getComponents) {
        Il2CppClass* goClass = findClass("UnityEngine.GameObject");
        if (goClass) getComponents = p_class_get_method_from_name(goClass, "GetComponents", 1);
    }
    if (!getComponents) return "no_getcomponents";
    void* args[1] = { p_type_get_object(p_class_get_type(componentClass)) };
    Il2CppException* exception = nullptr;
    Il2CppObject* result = p_runtime_invoke(getComponents, gameObject, args, &exception);
    if (exception || !result) return "invoke_fail";
    Il2CppArray* array = (Il2CppArray*) result;
    uintptr_t length = array->max_length;
    if (length > 64) length = 64;
    for (uintptr_t i = 0; i < length; i++) {
        Il2CppObject* item = (Il2CppObject*) array->vector[i];
        if (!isReadable(item, 0x10)) continue;
        if (!out.empty()) out += ", ";
        out += className(*(Il2CppClass**) item);
    }
    return out;
}

/**
 * 曲库网格探针：把 levelGrid（含基类）的字段、卡片子节点、每张卡片挂的组件写出来。
 * 只在手动放了 adxlink-probe 文件、并且曲库已经打开时跑一次。
 */
static void probeGrid(Il2CppObject* screen) {
    std::string out = "# 曲库网格探针\n\n";
    Il2CppObject* grid = readFieldObject(screen, "levelGrid");
    g_canvas = readFieldObject(screen, "canvas");
    if (!grid) { out += "levelGrid = null\n"; writeFile("adxlink-grid.txt", out); return; }

    out += "## levelGrid\n";
    dumpFields(grid, 5, out);

    static const MethodInfo* getTransform = nullptr;
    static const MethodInfo* getChildCount = nullptr;
    static const MethodInfo* getChild = nullptr;
    static const MethodInfo* getGameObject = nullptr;
    if (!getTransform) {
        Il2CppClass* component = findClass("UnityEngine.Component");
        if (component) {
            getTransform = p_class_get_method_from_name(component, "get_transform", 0);
            getGameObject = p_class_get_method_from_name(component, "get_gameObject", 0);
        }
    }
    if (!getChildCount) {
        Il2CppClass* transform = findClass("UnityEngine.Transform");
        if (transform) {
            getChildCount = p_class_get_method_from_name(transform, "get_childCount", 0);
            getChild = p_class_get_method_from_name(transform, "GetChild", 1);
        }
    }
    if (!getTransform || !getChildCount || !getChild || !getGameObject) {
        out += "\n缺少 Unity Transform 接口\n";
        writeFile("adxlink-grid.txt", out);
        return;
    }

    Il2CppException* exception = nullptr;
    Il2CppObject* transform = p_runtime_invoke(getTransform, grid, nullptr, &exception);
    if (exception || !transform) { out += "\ntransform 拿不到\n"; writeFile("adxlink-grid.txt", out); return; }
    exception = nullptr;
    void* count = p_runtime_invoke(getChildCount, transform, nullptr, &exception);
    int children = exception ? -1 : intFromInvoke(count);
    out += "\n## 卡片子节点：" + std::to_string(children) + "\n";

    for (int i = 0; i < children && i < 8; i++) {
        void* args[1] = { &i };
        exception = nullptr;
        Il2CppObject* child = p_runtime_invoke(getChild, transform, args, &exception);
        if (exception || !child) continue;
        exception = nullptr;
        Il2CppObject* gameObject = p_runtime_invoke(getGameObject, child, nullptr, &exception);
        if (exception || !gameObject) continue;
        out += "\n### 卡片[" + std::to_string(i) + "] 组件：" + componentNames(gameObject) + "\n";
        // 把卡片上那几个业务组件（LevelItem / DifficultyItem）的字段也写出来
        Il2CppArray* array = nullptr;
        static const MethodInfo* getComponents = nullptr;
        if (!getComponents) {
            Il2CppClass* goClass = findClass("UnityEngine.GameObject");
            Il2CppClass* componentClass = findClass("UnityEngine.Component");
            if (goClass && componentClass) {
                getComponents = p_class_get_method_from_name(goClass, "GetComponents", 1);
            }
        }
        if (getComponents) {
            Il2CppClass* componentClass = findClass("UnityEngine.Component");
            void* compArgs[1] = { p_type_get_object(p_class_get_type(componentClass)) };
            exception = nullptr;
            Il2CppObject* result = p_runtime_invoke(getComponents, gameObject, compArgs, &exception);
            if (!exception && result) array = (Il2CppArray*) result;
        }
        if (array) {
            uintptr_t length = array->max_length > 16 ? 16 : array->max_length;
            for (uintptr_t c = 0; c < length; c++) {
                Il2CppObject* component = (Il2CppObject*) array->vector[c];
                if (!isReadable(component, 0x10)) continue;
                std::string name = className(*(Il2CppClass**) component);
                if (name.find("LevelItem") == std::string::npos
                        && name.find("DifficultyItem") == std::string::npos) continue;
                out += "  ## " + name + " 字段：\n";
                dumpFields(component, 4, out);
            }
        }
    }
    writeFile("adxlink-grid.txt", out);
    logLine("曲库网格探针完成");
}

// UnityMain owns the round state and calls the same methods as the built-in screens.
enum class RoundStage { Idle, OpenLibrary, Refresh, Select, Verify, Armed, Started, Playing, Results, Failed };
static RoundStage g_roundStage = RoundStage::Idle;
static std::string g_roundRequest;
static std::string g_folder;
static std::string g_difficulty;
static std::string g_roundId;
static bool g_danRound;
static int g_roundMirror = -1;
static bool g_restoreMirror;
static bool g_previousMirrorEnabled;
static int32_t g_previousMirrorType;
static long long g_roundDeadline;
static uintptr_t g_selectedDifficulty;
static long long g_resultAt;

static bool invoke(const MethodInfo* method, Il2CppObject* instance, void** args,
                   Il2CppObject** result = nullptr) {
    if (!method) return false;
    Il2CppException* exception = nullptr;
    Il2CppObject* value = p_runtime_invoke(method, instance, args, &exception);
    if (result) *result = exception ? nullptr : value;
    if (exception) logLine("AstroDX method threw: %s", p_method_get_name(method));
    return !exception;
}

static const MethodInfo* objectMethod(Il2CppObject* object, const char* name, int count) {
    return object ? p_class_get_method_from_name(*(Il2CppClass**) object, name, count) : nullptr;
}

static Il2CppObject* getter(Il2CppObject* object, const char* name) {
    Il2CppObject* value = nullptr;
    invoke(objectMethod(object, name, 0), object, nullptr, &value);
    return value;
}

static Il2CppObject* sceneObject(const char* name) {
    Il2CppClass* type = findClass(name);
    static Il2CppClass* unityObject = findClass("UnityEngine.Object");
    static const MethodInfo* find = []() -> const MethodInfo* {
        if (!unityObject) return nullptr;
        void* cursor = nullptr;
        while (const MethodInfo* method = p_class_get_methods(unityObject, &cursor)) {
            if (strcmp(p_method_get_name(method), "FindFirstObjectByType") == 0
                    && p_method_get_param_count(method) == 1
                    && typeName(p_method_get_param(method, 0)) == "System.Type") return method;
        }
        return nullptr;
    }();
    if (!type || !find) return nullptr;
    void* args[] = {p_type_get_object(p_class_get_type(type))};
    Il2CppObject* result = nullptr;
    invoke(find, nullptr, args, &result);
    return result;
}

static bool isHomeOnTop() {
    Il2CppObject* home = sceneObject("AstroDX.Hub.Home.HomeScreen");
    if (!isActiveInHierarchy(home)) return false;
    Il2CppObject* navigation = getter(home, "get_NavigationContext");
    Il2CppObject* stack = readFieldObject(navigation, "stack");
    Il2CppObject* count = getter(stack, "get_Count");
    const size_t valueOffset = 2 * sizeof(void*);
    if (!count || !isReadable(count, valueOffset + sizeof(int32_t))) return false;
    int32_t depth;
    memcpy(&depth, reinterpret_cast<unsigned char*>(count) + valueOffset, sizeof(depth));
    return depth == 1;
}

static void updateHomeFooter() {
    static long long lastUpdate = 0;
    static std::string original;
    static std::string applied;
    if (!p_string_new || nowMs() - lastUpdate < 750) return;
    lastUpdate = nowMs();
    const std::string value = readFile("adxlink-home-footer.txt");
    if (value.empty() && applied.empty()) return;
    Il2CppObject* home = sceneObject("AstroDX.Hub.Home.HomeScreen");
    Il2CppObject* label = readFieldObject(home, "commitText");
    if (!label) return;
    const std::string current = readManagedString(getter(label, "get_text"));
    if (current != applied || applied.empty()) original = current;
    const std::string desired = value.empty() ? original : value;
    if (desired != current) {
        void* args[] = {p_string_new(desired.c_str())};
        if (!invoke(objectMethod(label, "set_text", 1), label, args)) return;
    }
    applied = value;
}

static bool activateAction(Il2CppObject* screen, const char* field) {
    Il2CppObject* button = readFieldObject(screen, field);
    Il2CppObject* action = readFieldObject(button, "click");
    if (!action) action = getter(button, "get_onClick");
    const MethodInfo* activate = objectMethod(action, "Invoke", 0);
    if (!activate) activate = objectMethod(action, "Dispatch", 0);
    return invoke(activate, action, nullptr);
}

static bool openLibraryFromHome(Il2CppObject* home) {
    const MethodInfo* open = objectMethod(home, "OnSongSelectButtonClicked", 0);
    if (open) return invoke(open, home, nullptr);
    Il2CppObject* navigation = getter(home, "get_NavigationContext");
    Il2CppClass* library = findClass("AstroDX.Hub.LevelSelection.LevelSelectionScreen");
    if (!navigation || !library) return false;
    const MethodInfo* push = objectMethod(navigation, "Push", 3);
    if (push && typeName(p_method_get_param(push, 0)) == "System.Type"
            && typeName(p_method_get_param(push, 1)) == "System.Object"
            && typeName(p_method_get_param(push, 2)) == "System.Boolean") {
        bool animate = false;
        void* args[] = {p_type_get_object(p_class_get_type(library)), nullptr, &animate};
        if (invoke(push, navigation, args)) return true;
    }
    return activateAction(home, "entryButton");
}

static std::string property(const std::string& message, const std::string& name) {
    const std::string key = name + "=";
    size_t start = 0;
    while (start < message.size()) {
        size_t end = message.find('\n', start);
        if (message.compare(start, key.size(), key) == 0)
            return message.substr(start + key.size(), end == std::string::npos
                    ? end : end - start - key.size());
        if (end == std::string::npos) break;
        start = end + 1;
    }
    return "";
}

static Il2CppObject* mirrorMod() {
    Il2CppObject* profile = callStaticObject("AstroDX.GameSettings.Settings", "get_Profile", 0, nullptr);
    return getter(getter(profile, "get_Mods"), "get_Mirror");
}

static bool setMirrorMod(Il2CppObject* mod, int32_t type, bool enabled) {
    Il2CppObject* config = getter(mod, "get_MirrorType");
    const MethodInfo* setType = objectMethod(config, "SetWithoutNotify", 1);
    const MethodInfo* setEnabled = objectMethod(mod, "set_Enabled", 1);
    if (!setType || !setEnabled) return false;
    void* typeArgs[] = {&type};
    void* enabledArgs[] = {&enabled};
    return invoke(setType, config, typeArgs) && invoke(setEnabled, mod, enabledArgs);
}

static int g_tapSpeedTenths;
static float g_previousTapSpeed;
static bool g_restoreTapSpeed;

static bool setTapSpeed(float value, bool remember) {
    Il2CppObject* profile = callStaticObject("AstroDX.GameSettings.Settings", "get_Profile", 0, nullptr);
    Il2CppObject* config = getter(getter(profile, "get_Gameplay"), "get_BaseTapSpeed");
    Il2CppObject* boxed = getter(config, "Get");
    const size_t offset = 2 * sizeof(void*);
    if (!isReadable(boxed, offset + sizeof(float)) || className(*(Il2CppClass**) boxed) != "System.Single") return false;
    const MethodInfo* setter = objectMethod(config, "SetWithoutNotify", 1);
    void* args[] = { &value };
    float old;
    memcpy(&old, reinterpret_cast<const char*>(boxed) + offset, sizeof(old));
    if (!setter || !invoke(setter, config, args)) return false;
    if (remember) {
        g_previousTapSpeed = old;
        g_restoreTapSpeed = true;
    }
    return true;
}

static void restoreMirror() {
    if (g_restoreTapSpeed && setTapSpeed(g_previousTapSpeed, false)) g_restoreTapSpeed = false;
    if (!g_restoreMirror) return;
    if (setMirrorMod(mirrorMod(), g_previousMirrorType, g_previousMirrorEnabled)) {
        g_restoreMirror = false;
        logLine("联机对局：已恢复原来的镜像设置");
    }
}

static bool applyRoundMirror() {
    if (g_roundMirror < 0) return true;
    Il2CppObject* mod = mirrorMod();
    Il2CppObject* type = getter(getter(mod, "get_MirrorType"), "Get");
    Il2CppObject* enabled = getter(mod, "get_Enabled");
    const size_t offset = 2 * sizeof(void*);
    if (!isReadable(type, offset + sizeof(int32_t)) || !isReadable(enabled, offset + sizeof(bool))) return false;
    memcpy(&g_previousMirrorType, reinterpret_cast<const char*>(type) + offset, sizeof(int32_t));
    memcpy(&g_previousMirrorEnabled, reinterpret_cast<const char*>(enabled) + offset, sizeof(bool));
    g_restoreMirror = true;
    if (!setMirrorMod(mod, g_roundMirror, g_roundMirror != 0)) return false;
    Il2CppObject* transform = getter(mod, "GetMirror");
    if (g_roundMirror != 0 && !transform) return false;
    logLine("联机对局：AstroDX MirrorMod=%d", g_roundMirror);
    if (transform) logLine("联机对局：镜像变换 %s", className(*(Il2CppClass**) transform).c_str());
    return true;
}

static void roundFailed(const char* reason) {
    restoreMirror();
    g_roundStage = RoundStage::Failed;
    writeFile("adxlink-step.txt", std::string("失败：") + reason);
    logLine("联机对局：%s", reason);
}

static uintptr_t selectedDifficulty() {
    Il2CppClass* persistent = findClass("AstroDX.Globals.Persistent");
    Il2CppObject* selected = nullptr;
    FieldInfo* backing = persistent ? p_class_get_field_from_name(persistent, "SelectedDifficultyBacking") : nullptr;
    if (backing && p_field_static_get_value) p_field_static_get_value(backing, &selected);
    if (!selected) selected = callStaticObject("AstroDX.Globals.Persistent", "get_SelectedDifficulty", 0, nullptr);
    if (!selected) return 0;
    Il2CppClass* type = *(Il2CppClass**) selected;
    if (className(type) == "AstroDX.Cache.Difficulty")
        return reinterpret_cast<uintptr_t>(selected);
    for (const char* getterName : {"Get", "get_Value", "get_CurrentValue"}) {
        for (Il2CppClass* cursor = type; cursor; cursor = p_class_get_parent(cursor)) {
            const MethodInfo* method = p_class_get_method_from_name(cursor, getterName, 0);
            Il2CppObject* value = nullptr;
            if (invoke(method, selected, nullptr, &value) && value
                    && className(*(Il2CppClass**) value) == "AstroDX.Cache.Difficulty") {
                return reinterpret_cast<uintptr_t>(value);
            }
        }
    }
    return 0;
}

static void prepareRound(const std::string& scene, Il2CppObject* screen, bool libraryOpen) {
    const std::string request = readFile("adxlink-launch.txt");
    if (request != g_roundRequest) {
        restoreMirror();
        g_roundRequest = request;
        g_roundStage = RoundStage::Idle;
        if (request.empty()) return;
        g_roundId = property(request, "round");
        g_danRound = property(request, "dan") == "true";
        g_tapSpeedTenths = g_danRound ? atoi(property(request, "speed").c_str()) : 0;
        const std::string mirror = property(request, "mirror");
        g_roundMirror = mirror.size() == 1 && mirror[0] >= '0' && mirror[0] <= '3' ? mirror[0] - '0' : -1;
        g_folder = property(request, "folder");
        g_difficulty = property(request, "difficulty");
        g_selectedDifficulty = 0;
        if (g_roundId.empty() || g_folder.empty() || g_difficulty.empty()) {
            roundFailed("开局请求不完整");
            return;
        }
        g_roundDeadline = nowMs() + 60000;
        g_roundStage = RoundStage::OpenLibrary;
    }
    if (g_roundStage < RoundStage::OpenLibrary || g_roundStage > RoundStage::Armed) return;
    if (nowMs() > g_roundDeadline && g_roundStage != RoundStage::Armed) {
        roundFailed("等待 AstroDX 曲库刷新或选谱超时");
        return;
    }
    if (scene != "Hub") return;

    if (g_roundStage == RoundStage::OpenLibrary) {
        if (!libraryOpen) {
            Il2CppObject* home = sceneObject("AstroDX.Hub.Home.HomeScreen");
            if (!home) return;
            if (!openLibraryFromHome(home)) {
                roundFailed("无法打开 AstroDX 曲库");
                return;
            }
        }
        g_roundStage = RoundStage::Refresh;
        logLine("联机对局：打开曲库");
        return;
    }
    if (!libraryOpen) return;
    if (g_roundStage == RoundStage::Refresh) {
        if (findLevelByFolder(g_folder)) {
            g_roundStage = RoundStage::Select;
            return;
        }
        // Invoke the game action that opens ReloadPopupScreen and runs its normal scan.
        if (!activateAction(screen, "reloadButton") && !activateAction(screen, "refreshButton")) {
            roundFailed("无法刷新 AstroDX 曲库");
            return;
        }
        g_roundStage = RoundStage::Select;
        logLine("联机对局：请求刷新曲库");
        writeFile("adxlink-step.txt", "正在刷新 AstroDX 曲库");
        return;
    }
    if (g_roundStage == RoundStage::Select) {
        if (sceneObject("AstroDX.Hub.LevelSelection.Reload.ReloadPopupScreen")) return;
        Il2CppObject* level = findLevelByFolder(g_folder);
        if (!level) return;
        Il2CppObject* difficulty = pickDifficulty(level, g_difficulty);
        if (!difficulty) {
            roundFailed("这首谱面缺少指定难度");
            return;
        }
        if (g_tapSpeedTenths >= 10 && g_tapSpeedTenths <= 100
                && !setTapSpeed(g_tapSpeedTenths / 10.0f, true)) {
            roundFailed("拍击流速设置未生效，请选择跟随游戏设置后重试");
            return;
        }
        if (!applyRoundMirror()) {
            roundFailed("无法应用 AstroDX 镜像设置");
            return;
        }
        void* args[] = {difficulty};
        if (!invoke(objectMethod(screen, "Select", 1), screen, args)) {
            roundFailed("AstroDX 选谱失败");
            return;
        }
        g_selectedDifficulty = reinterpret_cast<uintptr_t>(difficulty);
        g_roundStage = RoundStage::Verify;
        logLine("联机对局：已调用曲库 Select");
        return;
    }
    if (g_roundStage == RoundStage::Verify) {
        if (selectedDifficulty() != g_selectedDifficulty) return;
        g_roundStage = RoundStage::Armed;
        writeFile("adxlink-step.txt", "已选中");
        return;
    }

    const std::string start = readFile("adxlink-start-at.txt");
    if (property(start, "round") != g_roundId) return;
    long long target = atoll(property(start, "targetBootMs").c_str());
    struct timespec bootTime{};
    if (clock_gettime(CLOCK_BOOTTIME, &bootTime) != 0) return;
    long long started = static_cast<long long>(bootTime.tv_sec) * 1000 + bootTime.tv_nsec / 1000000;
    if (target <= 0 || started < target) return;
    if (started - target > 1500 || selectedDifficulty() != g_selectedDifficulty) {
        roundFailed("同步开局过期或选谱已变更");
        return;
    }
    if (!invoke(objectMethod(screen, "StartGame", 0), screen, nullptr)) {
        roundFailed("AstroDX 开局失败");
        return;
    }
    g_roundStage = RoundStage::Started;
    g_roundDeadline = nowMs() + 25000;
    writeFile("adxlink-start.txt", "now=" + std::to_string(started)
            + "\ndiff=" + std::to_string(started - target) + "\n");
    remove((g_outDir + "/adxlink-start-at.txt").c_str());
}

static double numericValue(Il2CppObject* boxed) {
    if (!boxed) return -1;
    const std::string type = className(*(Il2CppClass**) boxed);
    const unsigned char* data = reinterpret_cast<unsigned char*>(boxed) + 2 * sizeof(void*);
    if (type == "System.Double") return *reinterpret_cast<const double*>(data);
    if (type == "System.Single") return *reinterpret_cast<const float*>(data);
    if (type == "System.Int32") return *reinterpret_cast<const int32_t*>(data);
    return -1;
}

static bool captureResult() {
    Il2CppObject* manager = sceneObject("AstroDX.Results.ResultsManager");
    Il2CppObject* ticket = readFieldObject(manager, "_ticket");
    if (!ticket) return false;
    Il2CppObject* difficulty = getter(ticket, "get_Difficulty");
    if (reinterpret_cast<uintptr_t>(difficulty) != g_selectedDifficulty) return false;
    Il2CppObject* stats = getter(ticket, "get_Statistics");
    if (!stats) return false;
    Il2CppObject* valid = getter(stats, "get_Valid");
    if (!valid) return false;
    if (!*reinterpret_cast<const bool*>(reinterpret_cast<unsigned char*>(valid) + 2 * sizeof(void*))) {
        roundFailed("AstroDX 将本次游玩标记为无效成绩");
        return false;
    }
    bool whilePlaying = false;
    void* args[] = {&whilePlaying};
    Il2CppObject* achievementStats = getter(stats, "get_AchievementStats");
    Il2CppObject* value = nullptr;
    if (!invoke(objectMethod(achievementStats, "GetAchievement", 1), achievementStats, args, &value))
        return false;
    double achievement = numericValue(value);
    Il2CppObject* dx = getter(stats, "get_DxScoreStats");
    double dxScore = numericValue(getter(dx, "get_DxScore"));
    if (dxScore < 0) dxScore = numericValue(getter(dx, "get_TotalDxScore"));
    if (!std::isfinite(achievement) || achievement < 0 || achievement > 101 || dxScore < 0)
        return false;
    char score[300];
    snprintf(score, sizeof(score), "round=%s\nachievement=%.8f\ndxScore=%.0f\n",
             g_roundId.c_str(), achievement, dxScore);
    std::string result(score);
    if (g_danRound) {
        Il2CppObject* judgement = getter(stats, "get_JudgementStats");
        int great = static_cast<int>(numericValue(getter(judgement, "get_JudgedGreatCount")));
        int good = static_cast<int>(numericValue(getter(judgement, "get_JudgedGoodCount")));
        int miss = static_cast<int>(numericValue(getter(judgement, "get_JudgedMissCount")));
        result += "great=" + std::to_string(great) + "\ngood=" + std::to_string(good)
                + "\nmiss=" + std::to_string(miss) + "\n";
        logLine("段位结算：Great=%d Good=%d Miss=%d", great, good, miss);
    }
    writeFile("adxlink-round-score.txt", result);
    return true;
}


// ---------------------------------------------------------------- JNI

static bool resolveApi() {
    if (g_apiReady) return true;
    // 只能用 NOLOAD 看它有没有被 Unity 加载；主动 dlopen 会在 Unity 初始化前执行它的
    // JNI_OnLoad / 静态构造，直接把游戏带崩
    void* handle = dlopen("libil2cpp.so", RTLD_NOLOAD);
    if (!handle) return false;

#define BIND(name, type) p_##name = (type) dlsym(handle, "il2cpp_" #name)
    BIND(domain_get, fn_domain_get);
    BIND(domain_get_assemblies, fn_domain_get_assemblies);
    BIND(assembly_get_image, fn_assembly_get_image);
    BIND(class_from_name, fn_class_from_name);
    BIND(image_get_class_count, fn_image_get_class_count);
    BIND(image_get_class, fn_image_get_class);
    BIND(class_get_name, fn_class_get_name);
    BIND(class_get_namespace, fn_class_get_namespace);
    BIND(class_get_parent, fn_class_get_parent);
    BIND(class_get_fields, fn_class_get_fields);
    BIND(class_get_field_from_name, fn_class_get_field_from_name);
    BIND(class_get_methods, fn_class_get_methods);
    BIND(class_get_method_from_name, fn_class_get_method_from_name);
    BIND(method_get_name, fn_method_get_name);
    BIND(method_get_param_count, fn_method_get_param_count);
    BIND(method_get_param, fn_method_get_param);
    BIND(method_get_param_name, fn_method_get_param_name);
    BIND(method_get_return_type, fn_method_get_return_type);
    BIND(type_get_name, fn_type_get_name);
    BIND(class_get_type, fn_class_get_type);
    BIND(class_from_type, fn_class_from_type);
    BIND(class_is_valuetype, fn_class_is_valuetype);
    BIND(field_get_type, fn_field_get_type);
    BIND(field_get_name, fn_field_get_name);
    BIND(field_get_offset, fn_field_get_offset);
    BIND(runtime_invoke, fn_runtime_invoke);
    BIND(type_get_object, fn_type_get_object);
    BIND(field_static_get_value, fn_field_static_get_value);
    BIND(string_new, fn_string_new);
#undef BIND

    if (!p_domain_get || !p_runtime_invoke || !p_class_from_name) return false;
    g_apiReady = true;
    logLine("il2cpp API 就绪（handle=%p，枚举接口=%s）", handle,
            (p_image_get_class && p_image_get_class_count) ? "有" : "无");
    writeFile("adxlink-native.log", g_log);
    return true;
}

extern "C" JNIEXPORT void JNICALL
Java_com_adxlink_LinkApp_nativeInit(JNIEnv* env, jclass, jstring outDir) {
    if (outDir) {
        const char* chars = env->GetStringUTFChars(outDir, nullptr);
        if (chars) {
            g_outDir = chars;
            env->ReleaseStringUTFChars(outDir, chars);
        }
    }
}

/** 当前激活的 Unity 场景名：只是查一个静态结构，任何阶段调都安全 */
static std::string activeSceneName() {
    static const MethodInfo* getActive = nullptr;
    static const MethodInfo* getName = nullptr;
    static Il2CppClass* sceneClass = nullptr;
    if (!getActive) {
        Il2CppClass* manager = findClass("UnityEngine.SceneManagement.SceneManager");
        if (manager) getActive = p_class_get_method_from_name(manager, "GetActiveScene", 0);
        if (!getActive) {
            static bool once = false;
            if (!once) { once = true; logLine("场景：SceneManager=%p GetActiveScene=%p", manager, getActive); writeFile("adxlink-native.log", g_log); }
            return "";
        }
    }
    Il2CppException* exception = nullptr;
    void* scene = p_runtime_invoke(getActive, nullptr, nullptr, &exception);
    if (exception || !scene) {
        static bool once = false;
        if (!once) { once = true; logLine("场景：GetActiveScene 返回 %p（异常 %p）", scene, exception); writeFile("adxlink-native.log", g_log); }
        return "";
    }
    if (!sceneClass) sceneClass = findClass("UnityEngine.SceneManagement.Scene");
    if (sceneClass && !getName) getName = p_class_get_method_from_name(sceneClass, "get_name", 0);
    if (!getName) return "";
    exception = nullptr;
    // GetActiveScene 返回的是值类型，il2cpp_runtime_invoke 会给它装箱：
    // 真正的 Scene 数据在 klass + monitor 之后，调用实例方法要把这个地址当 this
    void* sceneData = (unsigned char*) scene + sizeof(void*) * 2;
    Il2CppObject* name = p_runtime_invoke(getName, sceneData, nullptr, &exception);
    if (exception || !name) {
        static bool once = false;
        if (!once) { once = true; logLine("场景：get_name 返回 %p（异常 %p）", name, exception); writeFile("adxlink-native.log", g_log); }
        return "";
    }
    std::string text = readManagedString(name);
    static bool once2 = false;
    if (!once2) { once2 = true; logLine("场景名读取成功：%s", text.c_str()); writeFile("adxlink-native.log", g_log); }
    return text;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_adxlink_LinkApp_nativeTick(JNIEnv* env, jclass) {
    if (!g_apiReady && !resolveApi()) return env->NewStringUTF("api_wait");

    if (!g_il2cppReady) {
        Il2CppDomain* domain = p_domain_get();
        if (!domain) return env->NewStringUTF("il2cpp_wait");
        size_t count = 0;
        const Il2CppAssembly** assemblies = p_domain_get_assemblies(domain, &count);
        if (!assemblies || count == 0) return env->NewStringUTF("asm_wait");
        g_il2cppReady = true;
        logLine("il2cpp 已初始化，程序集 %lu 个", (unsigned long) count);
    }

    // 场景名是最稳的「现在在哪」信号：只读一个静态结构，加载阶段调也不会崩
    static std::string lastScene;
    std::string scene = activeSceneName();
    if (scene.empty()) return env->NewStringUTF("scene_wait");
    if (scene != lastScene) {
        lastScene = scene;
        logLine("Unity 场景：%s", scene.c_str());
        writeFile("adxlink-scene.txt", scene);
        writeFile("adxlink-native.log", g_log);
    }

    if (scene == "Gameplay") {
        if (g_roundStage == RoundStage::Started) {
            g_roundStage = RoundStage::Playing;
            writeFile("adxlink-game-ready.txt", g_roundId);
        }
        return env->NewStringUTF("playing");
    }
    if (scene == "Results") {
        if (g_roundStage == RoundStage::Playing && captureResult()) {
            restoreMirror();
            g_roundStage = RoundStage::Results;
            g_resultAt = nowMs();
            logLine("已提取 AstroDX 本轮成绩");
        }
        const bool leaveResults = fileExists("adxlink-return-home.txt") || fileExists("adxlink-auto-busy.txt");
        if (g_roundStage == RoundStage::Results && g_resultAt && leaveResults && nowMs() - g_resultAt >= 1100) {
            Il2CppObject* manager = sceneObject("AstroDX.Results.ResultsManager");
            const MethodInfo* next = objectMethod(manager, "NavigateNext", 0);
            if (!next) next = objectMethod(manager, "OnNextClicked", 0);
            if (invoke(next, manager, nullptr)) g_resultAt = nowMs() + 1500;
        }
        return env->NewStringUTF(g_roundStage == RoundStage::Results ? "round_results" : "results");
    }
    if (g_roundStage == RoundStage::Started && nowMs() > g_roundDeadline)
        roundFailed("AstroDX 未进入游玩场景");
    if (g_roundStage == RoundStage::Playing)
        roundFailed("本轮游玩提前退出");

    // 诊断导出：必须手动放 adxlink-dump 文件才跑，绝不自动执行
    // （之前在启动时自动 dump，解引用到垃圾指针会把整个游戏带崩）
    if (!g_dumped && fileExists("adxlink-dump")) {
        dumpStructs();
        g_dumped = true;
        writeFile("adxlink-native.log", g_log);
    }

    // 曲库网格探针：手动放 adxlink-probe 文件、并且曲库真的开着时才跑一次
    if (fileExists("adxlink-probe")) {
        Il2CppObject* probeScreen = callStaticObject(
                "AstroDX.Hub.LevelSelection.LevelSelectionScreen", "get_Instance", 0, nullptr);
        if (probeScreen && isReadable(probeScreen, 0x10) && isActiveInHierarchy(probeScreen)) {
            probeGrid(probeScreen);
            remove((g_outDir + "/adxlink-probe").c_str());
            writeFile("adxlink-native.log", g_log);
        }
    }

    // 常态只读一个静态字段（选曲界面单例），把「曲库开没开」写到文件里给大厅进程看。
    // 这是纯字段读取，不碰 Unity 的对象图，任何时候调都安全。
    Il2CppObject* library = callStaticObject(
            "AstroDX.Hub.LevelSelection.LevelSelectionScreen", "get_Instance", 0, nullptr);
    bool instance = library && isReadable(library, 0x10) && !looksDestroyed(library);
    // 单例是开机就建好的（一直存在），真正「曲库开着」要看它的 GameObject 是否激活
    bool open = instance && isActiveInHierarchy(library);
    if (scene == "Hub" && fileExists("adxlink-return-home.txt")) {
        if (isHomeOnTop()) {
            remove((g_outDir + "/adxlink-return-home.txt").c_str());
        } else if (open) {
            Il2CppObject* navigation = getter(library, "get_NavigationContext");
            if (invoke(objectMethod(navigation, "Pop", 0), navigation, nullptr))
                remove((g_outDir + "/adxlink-return-home.txt").c_str());
        }
    }
    prepareRound(scene, library, open);
    if (open != g_libraryOpen) {
        g_libraryOpen = open;
        writeFile("adxlink-screen.txt", open ? "library" : "other");
        logLine("曲库界面：%s", open ? "已打开" : "已关闭");
    }
    // 诊断用：单例存在 != 面板可见，两个值都写出来方便判断
    {
        static int lastInstance = -1;
        static int lastOpen = -1;
        int i = instance ? 1 : 0;
        int o = open ? 1 : 0;
        if (i != lastInstance || o != lastOpen) {
            lastInstance = i;
            lastOpen = o;
            writeFile("adxlink-screen-detail.txt",
                      std::string("instance=") + (instance ? "1" : "0")
                      + " active=" + (open ? "1" : "0") + "\n");
        }
    }
    const char* where = "other";
    if (open) where = "library";
    else if (scene == "Hub" && isHomeOnTop()) {
        where = "home";
        updateHomeFooter();
    }
    else if (scene == "Gameplay") where = "playing";
    return env->NewStringUTF(where);
}
