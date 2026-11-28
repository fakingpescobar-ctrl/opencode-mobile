#include <vulkan/vulkan.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include "shaders.h"

#define CHECK(expr) do {                                                        \
    VkResult r_ = (expr);                                                       \
    if (r_ != VK_SUCCESS) {                                                     \
        fprintf(stderr, "VKFAIL %s:%d %s = %d\n", __FILE__, __LINE__, #expr, (int) r_); \
        exit(2);                                                                \
    }                                                                           \
} while (0)

#ifndef VK_KHR_8BIT_STORAGE_EXTENSION_NAME
#define VK_KHR_8BIT_STORAGE_EXTENSION_NAME "VK_KHR_8bit_storage"
#endif
#ifndef VK_KHR_16BIT_STORAGE_EXTENSION_NAME
#define VK_KHR_16BIT_STORAGE_EXTENSION_NAME "VK_KHR_16bit_storage"
#endif

#define MAX_TILES 4
#define TILE_M 64u
#define TILE_N 64u
#define TILE_K 32u

static FILE * g_out = NULL;

static void out(const char * fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    vfprintf(g_out, fmt, ap);
    va_end(ap);
    va_start(ap, fmt);
    vfprintf(stdout, fmt, ap);
    va_end(ap);
    fflush(g_out);
    fflush(stdout);
}

static uint64_t mono_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t) ts.tv_sec * 1000000000ull + (uint64_t) ts.tv_nsec;
}

static int cmp_u64(const void * a, const void * b) {
    uint64_t x = *(const uint64_t *) a, y = *(const uint64_t *) b;
    return x < y ? -1 : x > y ? 1 : 0;
}

static long read_long(const char * path) {
    FILE * f = fopen(path, "r");
    if (!f) return -1;
    long v = -1;
    if (fscanf(f, "%ld", &v) != 1) v = -1;
    fclose(f);
    return v;
}

static void thermal(long * temp_c, long * cpu0_khz, long * cpu6_khz) {
    long best = -1;
    for (int z = 0; z < 12; ++z) {
        char p[128];
        snprintf(p, sizeof p, "/sys/class/thermal/thermal_zone%d/temp", z);
        long v = read_long(p);
        if (v > 1000) v /= 1000;
        if (v > best) best = v;
    }
    *temp_c = best;
    *cpu0_khz = read_long("/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq");
    *cpu6_khz = read_long("/sys/devices/system/cpu/cpu6/cpufreq/scaling_cur_freq");
}

static uint64_t fnv1a(const void * data, size_t len) {
    const uint8_t * p = (const uint8_t *) data;
    uint64_t h = 1469598103934665603ull;
    for (size_t i = 0; i < len; ++i) {
        h ^= p[i];
        h *= 1099511628211ull;
    }
    return h;
}

static void make_buffer(VkDevice dev, VkPhysicalDevice phys, VkDeviceSize size,
                        VkBuffer * buf, VkDeviceMemory * mem, void ** mapped) {
    VkBufferCreateInfo bci = { .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
                               .size = size,
                               .usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
                               .sharingMode = VK_SHARING_MODE_EXCLUSIVE };
    CHECK(vkCreateBuffer(dev, &bci, NULL, buf));
    VkMemoryRequirements req;
    vkGetBufferMemoryRequirements(dev, *buf, &req);
    VkPhysicalDeviceMemoryProperties props;
    vkGetPhysicalDeviceMemoryProperties(phys, &props);
    const VkMemoryPropertyFlags want = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
                                       VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    uint32_t type = 0;
    for (; type < props.memoryTypeCount; ++type) {
        if ((req.memoryTypeBits & (1u << type)) &&
            (props.memoryTypes[type].propertyFlags & want) == want) break;
    }
    if (type == props.memoryTypeCount) {
        fprintf(stderr, "no host-visible coherent memory type\n");
        exit(2);
    }
    VkMemoryAllocateInfo ai = { .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                                .allocationSize = req.size,
                                .memoryTypeIndex = type };
    CHECK(vkAllocateMemory(dev, &ai, NULL, mem));
    CHECK(vkBindBufferMemory(dev, *buf, *mem, 0));
    CHECK(vkMapMemory(dev, *mem, 0, size, 0, mapped));
}

static VkPipeline make_pipeline(VkDevice dev, VkPipelineLayout layout,
                                const uint32_t * spv, uint32_t words) {
    VkShaderModuleCreateInfo sci = { .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
                                     .codeSize = words * 4,
                                     .pCode = spv };
    VkShaderModule mod = VK_NULL_HANDLE;
    CHECK(vkCreateShaderModule(dev, &sci, NULL, &mod));
    VkComputePipelineCreateInfo pci = { .sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
                                        .stage = { .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
                                                   .stage = VK_SHADER_STAGE_COMPUTE_BIT,
                                                   .module = mod,
                                                   .pName = "main" },
                                        .layout = layout };
    VkPipeline pipe = VK_NULL_HANDLE;
    CHECK(vkCreateComputePipelines(dev, VK_NULL_HANDLE, 1, &pci, NULL, &pipe));
    vkDestroyShaderModule(dev, mod, NULL);
    return pipe;
}

int main(int argc, char ** argv) {
    int iters = 200, warmup = 20;
    const char * outfile = NULL;
    for (int i = 1; i < argc; ++i) {
        if (!strcmp(argv[i], "--iters") && i + 1 < argc) iters = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--warmup") && i + 1 < argc) warmup = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--out") && i + 1 < argc) outfile = argv[++i];
    }
    if (iters < 3) iters = 3;
    if (warmup < 0) warmup = 0;
    g_out = stdout;
    if (outfile) {
        FILE * f = fopen(outfile, "w");
        if (!f) { fprintf(stderr, "cannot open %s\n", outfile); return 2; }
        g_out = f;
    }
    out("{\"event\":\"start\",\"iters\":%d,\"warmup\":%d,\"period_ns\":", iters, warmup);

    VkApplicationInfo ai = { .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
                             .pApplicationName = "g10-coopbench",
                             .apiVersion = VK_API_VERSION_1_3 };
    VkInstanceCreateInfo ici = { .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
                                 .pApplicationInfo = &ai };
    VkInstance inst = VK_NULL_HANDLE;
    CHECK(vkCreateInstance(&ici, NULL, &inst));

    uint32_t nd = 0;
    CHECK(vkEnumeratePhysicalDevices(inst, &nd, NULL));
    if (!nd) { fprintf(stderr, "no Vulkan device\n"); return 2; }
    VkPhysicalDevice phys = VK_NULL_HANDLE;
    {
        VkPhysicalDevice devs[8];
        uint32_t n = nd > 8 ? 8 : nd;
        CHECK(vkEnumeratePhysicalDevices(inst, &n, devs));
        phys = devs[0];
    }
    VkPhysicalDeviceProperties dprops;
    vkGetPhysicalDeviceProperties(phys, &dprops);
    out("%.6f,\"device\":\"%s\"}\n", (double) dprops.limits.timestampPeriod, dprops.deviceName);

    uint32_t qf = 0, found = 0;
    {
        uint32_t nq = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(phys, &nq, NULL);
        VkQueueFamilyProperties qp[16];
        uint32_t nn = nq > 16 ? 16 : nq;
        vkGetPhysicalDeviceQueueFamilyProperties(phys, &nn, qp);
        for (uint32_t i = 0; i < nn; ++i) {
            if ((qp[i].queueFlags & VK_QUEUE_COMPUTE_BIT) && qp[i].timestampValidBits) {
                qf = i; found = 1; break;
            }
        }
    }
    if (!found) { fprintf(stderr, "no compute queue with timestamps\n"); return 2; }

    const char * exts[] = {
        VK_KHR_COOPERATIVE_MATRIX_EXTENSION_NAME,
        VK_KHR_8BIT_STORAGE_EXTENSION_NAME,
        VK_KHR_16BIT_STORAGE_EXTENSION_NAME
    };
    VkPhysicalDeviceFeatures base = { 0 };
    base.shaderInt16 = VK_TRUE;
    VkPhysicalDeviceFeatures2 feats2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2,
                                         .features = base };
    VkPhysicalDeviceVulkan11Features v11 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES };
    v11.storageBuffer16BitAccess = VK_TRUE;
    feats2.pNext = &v11;
    VkPhysicalDeviceShaderFloat16Int8Features f8i = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES };
    f8i.shaderInt8 = VK_TRUE;
    VkPhysicalDevice8BitStorageFeatures s8 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_8BIT_STORAGE_FEATURES };
    s8.storageBuffer8BitAccess = VK_TRUE;
    VkPhysicalDeviceCooperativeMatrixFeaturesKHR cm = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_COOPERATIVE_MATRIX_FEATURES_KHR };
    cm.cooperativeMatrix = VK_TRUE;
    v11.pNext = &f8i; f8i.pNext = &s8; s8.pNext = &cm;

    /* Diagnostic: query exactly what the driver reports for each requested feature. */
    VkPhysicalDeviceFeatures2 qf2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2 };
    VkPhysicalDeviceVulkan11Features qv11 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES };
    VkPhysicalDeviceShaderFloat16Int8Features qf8i = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES };
    VkPhysicalDevice8BitStorageFeatures qs8 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_8BIT_STORAGE_FEATURES };
    VkPhysicalDeviceCooperativeMatrixFeaturesKHR qcm = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_COOPERATIVE_MATRIX_FEATURES_KHR };
    qf2.pNext = &qv11; qv11.pNext = &qf8i; qf8i.pNext = &qs8; qs8.pNext = &qcm;
    vkGetPhysicalDeviceFeatures2(phys, &qf2);
    out("{\"event\":\"features\",\"shaderInt16\":%d,\"shaderInt8\":%d,\"storage16\":%d,"
        "\"storage8\":%d,\"uniform8\":%d,\"push8\":%d,\"coop\":%d}\n",
        qf2.features.shaderInt16, qf8i.shaderInt8, qv11.storageBuffer16BitAccess,
        qs8.storageBuffer8BitAccess, qs8.uniformAndStorageBuffer8BitAccess,
        qs8.storagePushConstant8, qcm.cooperativeMatrix);

    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci = { .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
                                    .queueFamilyIndex = qf,
                                    .queueCount = 1,
                                    .pQueuePriorities = &prio };
    VkDeviceCreateInfo dci = { .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
                               .pNext = &feats2,
                               .queueCreateInfoCount = 1,
                               .pQueueCreateInfos = &qci,
                               .enabledExtensionCount = (uint32_t) (sizeof exts / sizeof exts[0]),
                               .ppEnabledExtensionNames = exts };
    VkDevice dev = VK_NULL_HANDLE;
    CHECK(vkCreateDevice(phys, &dci, NULL, &dev));
    out("{\"event\":\"stage\",\"stage\":\"device-ok\"}\n");
    VkQueue queue = VK_NULL_HANDLE;
    vkGetDeviceQueue(dev, qf, 0, &queue);

    const VkDeviceSize size_a = (VkDeviceSize) MAX_TILES * TILE_M * TILE_K;
    const VkDeviceSize size_b = (VkDeviceSize) TILE_K * TILE_N;
    const VkDeviceSize size_c = (VkDeviceSize) MAX_TILES * TILE_M * TILE_N * 4;
    VkBuffer ba = VK_NULL_HANDLE, bb = VK_NULL_HANDLE, bc_s = VK_NULL_HANDLE, bc_c = VK_NULL_HANDLE;
    VkDeviceMemory ma = VK_NULL_HANDLE, mb = VK_NULL_HANDLE, mc_s = VK_NULL_HANDLE, mc_c = VK_NULL_HANDLE;
    int8_t * pa = NULL, * pb = NULL;
    int32_t * pcs = NULL, * pcc = NULL;
    make_buffer(dev, phys, size_a, &ba, &ma, (void **) &pa);
    make_buffer(dev, phys, size_b, &bb, &mb, (void **) &pb);
    make_buffer(dev, phys, size_c, &bc_s, &mc_s, (void **) &pcs);
    make_buffer(dev, phys, size_c, &bc_c, &mc_c, (void **) &pcc);
    memset(pcs, 0, size_c);
    memset(pcc, 0, size_c);
    out("{\"event\":\"stage\",\"stage\":\"buffers-ok\"}\n");

    uint32_t seed = 0x12345678u;
    for (VkDeviceSize i = 0; i < size_a; ++i) {
        seed = seed * 1664525u + 1013904223u;
        pa[i] = (int8_t) ((seed >> 24) % 17) - 8;
    }
    for (VkDeviceSize i = 0; i < size_b; ++i) {
        seed = seed * 1664525u + 1013904223u;
        pb[i] = (int8_t) ((seed >> 24) % 17) - 8;
    }
    out("{\"event\":\"stage\",\"stage\":\"seed-ok\"}\n");

    VkDescriptorSetLayoutBinding bind[3];
    memset(bind, 0, sizeof bind);
    for (uint32_t i = 0; i < 3; ++i) {
        bind[i].binding = i;
        bind[i].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        bind[i].descriptorCount = 1;
        bind[i].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
    }
    VkDescriptorSetLayoutCreateInfo dslci = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
                                              .bindingCount = 3, .pBindings = bind };
    VkDescriptorSetLayout dsl = VK_NULL_HANDLE;
    CHECK(vkCreateDescriptorSetLayout(dev, &dslci, NULL, &dsl));
    out("{\"event\":\"stage\",\"stage\":\"dsl-ok\"}\n");
    VkPushConstantRange pcr = { .stageFlags = VK_SHADER_STAGE_COMPUTE_BIT, .offset = 0, .size = 4 };
    VkPipelineLayoutCreateInfo plci = { .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
                                        .setLayoutCount = 1, .pSetLayouts = &dsl,
                                        .pushConstantRangeCount = 1, .pPushConstantRanges = &pcr };
    VkPipelineLayout layout = VK_NULL_HANDLE;
    CHECK(vkCreatePipelineLayout(dev, &plci, NULL, &layout));
    out("{\"event\":\"stage\",\"stage\":\"playout-ok\"}\n");
    VkDescriptorPoolSize ps = { .type = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .descriptorCount = 6 };
    VkDescriptorPoolCreateInfo dpci = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
                                        .maxSets = 2, .poolSizeCount = 1, .pPoolSizes = &ps };
    VkDescriptorPool pool = VK_NULL_HANDLE;
    CHECK(vkCreateDescriptorPool(dev, &dpci, NULL, &pool));
    out("{\"event\":\"stage\",\"stage\":\"pool-ok\"}\n");
    VkDescriptorSet sets[2];
    VkDescriptorSetLayout layouts[2] = { dsl, dsl };
    VkDescriptorSetAllocateInfo dai = { .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                        .descriptorPool = pool, .descriptorSetCount = 2, .pSetLayouts = layouts };
    CHECK(vkAllocateDescriptorSets(dev, &dai, sets));
    out("{\"event\":\"stage\",\"stage\":\"descriptors-ok\"}\n");

    for (int v = 0; v < 2; ++v) {
        VkDescriptorBufferInfo bi[3] = {
            { .buffer = ba, .offset = 0, .range = size_a },
            { .buffer = bb, .offset = 0, .range = size_b },
            { .buffer = v ? bc_c : bc_s, .offset = 0, .range = size_c }
        };
        VkWriteDescriptorSet w[3];
        memset(w, 0, sizeof w);
        for (uint32_t i = 0; i < 3; ++i) {
            w[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
            w[i].dstSet = sets[v];
            w[i].dstBinding = i;
            w[i].descriptorCount = 1;
            w[i].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
            w[i].pBufferInfo = &bi[i];
        }
        vkUpdateDescriptorSets(dev, 3, w, 0, NULL);
    }

    out("{\"event\":\"stage\",\"stage\":\"pipeline-scalar\"}\n");
    VkPipeline pipes[2] = {
        make_pipeline(dev, layout, scalar_spv, SCALAR_SPV_WORDS),
        make_pipeline(dev, layout, coop_spv, COOP_SPV_WORDS)
    };
    out("{\"event\":\"stage\",\"stage\":\"pipelines-ok\"}\n");

    VkQueryPoolCreateInfo qpci = { .sType = VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO,
                                   .queryType = VK_QUERY_TYPE_TIMESTAMP, .queryCount = 2 };
    VkQueryPool qp = VK_NULL_HANDLE;
    CHECK(vkCreateQueryPool(dev, &qpci, NULL, &qp));
    VkCommandPoolCreateInfo cpci = { .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
                                     .queueFamilyIndex = qf,
                                     .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT };
    VkCommandPool cp = VK_NULL_HANDLE;
    CHECK(vkCreateCommandPool(dev, &cpci, NULL, &cp));
    VkCommandBufferAllocateInfo cbai = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
                                         .commandPool = cp, .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
                                         .commandBufferCount = 1 };
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    CHECK(vkAllocateCommandBuffers(dev, &cbai, &cmd));
    VkFenceCreateInfo fci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    VkFence fence = VK_NULL_HANDLE;
    CHECK(vkCreateFence(dev, &fci, NULL, &fence));

    static const uint32_t grids[4][2] = { {1,1}, {2,1}, {4,1}, {1,4} };
    uint64_t ns[256];
    if (iters > 256) iters = 256;

    for (int g = 0; g < 4; ++g) {
        uint32_t gn = grids[g][0], gm = grids[g][1];
        for (int v = 0; v < 2; ++v) {
            out("{\"event\":\"stage\",\"stage\":\"dispatch\",\"grid\":\"%ux%u\",\"variant\":\"%s\"}\n",
                gn, gm, v ? "coop" : "scalar");
            long t0 = -1, f0 = -1, f6 = -1;
            thermal(&t0, &f0, &f6);
            for (int i = 0; i < warmup + iters; ++i) {
                int timed = i >= warmup;
                VkCommandBufferBeginInfo bi = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                                                .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT };
                CHECK(vkResetCommandBuffer(cmd, 0));
                CHECK(vkBeginCommandBuffer(cmd, &bi));
                if (timed) {
                    vkCmdResetQueryPool(cmd, qp, 0, 2);
                    vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, qp, 0);
                }
                vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipes[v]);
                vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, 1, &sets[v], 0, NULL);
                vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, 4, &gn);
                vkCmdDispatch(cmd, gn, gm, 1);
                if (timed) vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, qp, 1);
                CHECK(vkEndCommandBuffer(cmd));
                VkSubmitInfo si = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
                                    .commandBufferCount = 1, .pCommandBuffers = &cmd };
                CHECK(vkQueueSubmit(queue, 1, &si, fence));
                CHECK(vkWaitForFences(dev, 1, &fence, VK_TRUE, 30ull * 1000000000ull));
                CHECK(vkResetFences(dev, 1, &fence));
                if (timed) {
                    uint64_t ts[2] = {0, 0};
                    CHECK(vkGetQueryPoolResults(dev, qp, 0, 2, sizeof ts, ts, sizeof ts[0],
                                                VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WAIT_BIT));
                    ns[i - warmup] = (uint64_t) ((double) (ts[1] > ts[0] ? ts[1] - ts[0] : 0) *
                                                  dprops.limits.timestampPeriod);
                }
            }
            qsort(ns, (size_t) iters, sizeof ns[0], cmp_u64);
            uint64_t median = ns[iters / 2];
            long t1 = -1, f1 = -1, f7 = -1;
            thermal(&t1, &f1, &f7);
            uint64_t ck = fnv1a(v ? (void *) pcc : (void *) pcs, (size_t) size_c);
            out("{\"variant\":\"%s\",\"grid\":\"%ux%u\",\"n\":%d,\"median_ns\":%llu,"
                "\"min_ns\":%llu,\"max_ns\":%llu,\"checksum\":\"%016llx\","
                "\"thermal_before\":{\"tempC\":%ld,\"cpu0\":%ld,\"cpu6\":%ld},"
                "\"thermal_after\":{\"tempC\":%ld,\"cpu0\":%ld,\"cpu6\":%ld}}\n",
                v ? "coop" : "scalar", gn, gm, iters,
                (unsigned long long) median, (unsigned long long) ns[0],
                (unsigned long long) ns[iters - 1], (unsigned long long) ck,
                t0, f0, f6, t1, f1, f7);
        }
    }

    if (g_out != stdout) fclose(g_out);
    vkDestroyFence(dev, fence, NULL);
    vkDestroyCommandPool(dev, cp, NULL);
    vkDestroyQueryPool(dev, qp, NULL);
    for (int v = 0; v < 2; ++v) vkDestroyPipeline(dev, pipes[v], NULL);
    vkDestroyPipelineLayout(dev, layout, NULL);
    vkDestroyDescriptorPool(dev, pool, NULL);
    vkDestroyDescriptorSetLayout(dev, dsl, NULL);
    vkUnmapMemory(dev, ma); vkUnmapMemory(dev, mb);
    vkUnmapMemory(dev, mc_s); vkUnmapMemory(dev, mc_c);
    vkFreeMemory(dev, ma, NULL); vkFreeMemory(dev, mb, NULL);
    vkFreeMemory(dev, mc_s, NULL); vkFreeMemory(dev, mc_c, NULL);
    vkDestroyBuffer(dev, ba, NULL); vkDestroyBuffer(dev, bb, NULL);
    vkDestroyBuffer(dev, bc_s, NULL); vkDestroyBuffer(dev, bc_c, NULL);
    vkDestroyDevice(dev, NULL);
    vkDestroyInstance(inst, NULL);
    return 0;
}
