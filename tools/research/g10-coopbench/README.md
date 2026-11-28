# G10: vk-coopbench

Небольшой автономный Vulkan-микробенч для CPH2747: сравнивает scalar- и
coopmat-реализации одного и того же int8 `64×64×32` matmul. Не зависит от ggml.

Единственная переменная между вариантами — шейдер. Входные A/B, выходной
формат int32, размеры, grid, число итераций, очередь и timestamp-запросы
одинаковы. Корректность проверяется FNV-1a контрольной суммой выходного буфера.

## Комбинация coopmat

`vk-probe` сообщает для Adreno 840 18 пар; выбрана `cm[3]`:
`M=64 N=64 K=32`, `A=SINT8`, `B=SINT8`, `C/Result=SINT32` (scope subgroup).
Попытка использовать SINT16-аккумулятор отвергается драйвером:
`Cannot find dst function body, 'mm_mad_64_32_64_sint8_sint8_sint16_sint16_…'`.

## Сборка (Windows, NDK 27.1.12297006)

```powershell
$glslc = 'C:\Users\BIGBRO\tools\research\vulkan-sdk-extract\Bin\glslc.exe'  # shaderc v2026.4
& $glslc --target-env=vulkan1.3 -o scalar.spv scalar.comp
& $glslc --target-env=vulkan1.3 -o coop.spv   coop.comp
# shaders.h уже сгенерирован из этих .spv; при изменении шейдеров регенерировать
$clang = 'C:\Users\BIGBRO\AppData\Local\Android\Sdk\ndk\27.1.12297006\toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe'
$sys = 'C:\Users\BIGBRO\AppData\Local\Android\Sdk\ndk\27.1.12297006\toolchains\llvm\prebuilt\windows-x86_64\sysroot'
& $clang --target=aarch64-linux-android33 --sysroot=$sys -O2 -std=c11 -o vk-coopbench vk-coopbench.c -lvulkan -lm
```

Штатный `glslc` из NDK (shaderc v2022.3) coopmat не понимает: нужен v2026.4
из Vulkan SDK 1.4.363.1.

## Запуск на устройстве

```powershell
$adb = 'C:\Users\BIGBRO\AppData\Local\Android\Sdk\platform-tools\adb.exe'
$dst = '/data/user/0/org.opencode.mobile.debug/files/qwen3-tts-arm-research/g10-coopmat'
& $adb push vk-coopbench /data/local/tmp/vk-coopbench
& $adb shell "run-as org.opencode.mobile.debug sh -c 'mkdir -p $dst && cp /data/local/tmp/vk-coopbench $dst/vk-coopbench && chmod 700 $dst/vk-coopbench'"
& $adb shell "run-as org.opencode.mobile.debug sh -c 'cd $dst && toybox timeout 90 ./vk-coopbench --iters 200 --warmup 20 --out run.json'"
```

Выход — JSON-строки на stdout и в `run.json`: `start`, `features`, `stage`,
затем по строке `variant` на каждый из 4 grid × 2 варианта.

## Известные ловушки

- `VK_EXT_shader_{8,16}bit_storage` на устройстве отсутствуют: нужны
  `VK_KHR_8bit_storage` / `VK_KHR_16bit_storage`.
- Драйвер не поддерживает `uniformAndStorageBuffer8BitAccess` и
  `storagePushConstant8` — их нельзя запрашивать при `vkCreateDevice`.
- `vkAllocateDescriptorSets(descriptorSetCount=2, pSetLayouts=&dsl)` падает:
  нужен массив из двух layout.
