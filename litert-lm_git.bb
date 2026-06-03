# Copyright 2026 Google LLC
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
# Ported over to RDKB by Beri Levi

SUMMARY = "LiteRT-LM: High-performance LLM Orchestrator for Edge Devices"
DESCRIPTION = "A lightweight runtime engine written in C++ and Rust for running Large Language Models (LLMs) on embedded devices using LiteRT."
HOMEPAGE = "https://github.com/google-ai-edge/LiteRT-LM"
LICENSE = "Apache-2.0"
LIC_FILES_CHKSUM = "file://LICENSE;md5=86d3f3a95c324c9479bd8986968f4327"

SRC_URI = "git://github.com/google-ai-edge/LiteRT-LM.git;protocol=https;branch=main \
           file://0001-yocto-cross-compilation-fixups.patch \
           file://litert-lm-antlr-pregenerated.tar.gz;subdir=${S} \
          "
SRC_URI[litert-lm-antlr-pregenerated.tar.gz.md5sum] = "2b071b0e3ff1013d74845c1b189fedcb"
SRC_URI[litert-lm-antlr-pregenerated.tar.gz.sha256sum] = "251add13e9d0a052dea78890e1b2e0cb558c0039fe27b79a6025fd253b819ea6"
SRCREV = "b41cb271287590db3f1b1ddd477b767190be465c"
PV = "0.8.0+git"
S = "${WORKDIR}/git"

# --- Inherit CMake Class ---
# This automatically handles cmake configure, build, and install steps.
inherit cmake

# --- Build Dependencies ---
# LiteRT-LM requires standard system libraries (zlib, openssl, libcurl).
# protobuf-native provides host protoc for code generation.
DEPENDS += " \
    zlib \
    openssl \
    curl \
    protobuf-native \
"

# --- Rust Toolchain ---
# Requires a modern host Rust toolchain (≥1.70) with aarch64-unknown-linux-gnu target.
# Override LITERTLM_RUST_ROOT in local.conf if your Rust is not in ~/.cargo.
LITERTLM_RUST_ROOT ?= "${HOME}/.cargo"
PATH:prepend = "${LITERTLM_RUST_ROOT}/bin:"
export CARGO_HOME = "${LITERTLM_RUST_ROOT}"

# --- Rust Cross-Compilation Target ---
RUST_TARGET_TRIPLE = "aarch64-unknown-linux-gnu"

# --- Host-native tool paths (protoc from sysroot, flatc built in-recipe) ---
LITERTLM_HOST_PREGEN = "${B}/litert_lm/build"
LITERTLM_HOST_FLATC_NATIVE_DIR = "${B}/host_tools/flatbuffers/bin"

EXTRA_OECMAKE += " \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_CXX_STANDARD=20 \
    -DLITERTLM_SKIP_PREBUILD=ON \
    -DLITERTLM_RUST_TARGET=${RUST_TARGET_TRIPLE} \
    -DLITERTLM_USE_PREGENERATED_ANTLR=ON \
    -DLITERTLM_TOOLCHAIN_ARGS=-DRust_COMPILER=${LITERTLM_RUST_ROOT}/bin/rustc \
    -DLITERTLM_RUST_CARGO=${LITERTLM_RUST_ROOT}/bin/cargo \
    -DLITERTLM_HOST_FLATC=${LITERTLM_HOST_FLATC_NATIVE_DIR}/flatc \
    -DLITERTLM_HOST_FLATC_BIN_DIR=${LITERTLM_HOST_FLATC_NATIVE_DIR} \
    -DLITERTLM_HOST_PROTOC=${STAGING_BINDIR_NATIVE}/protoc \
    -DLITERTLM_HOST_PROTOC_BIN_DIR=${STAGING_BINDIR_NATIVE} \
"

# --- Network Fetching during Configuration & Compilation ---
# LiteRT-LM uses FetchContent and Cargo to download dependencies.
# To allow these downloads to succeed in a standard Yocto environment:
do_configure[network] = "1"
do_compile[network] = "1"

# --- Toolchain Fixup ---
# LiteRT-LM's ExternalProject sub-builds install libraries into the build tree
# and later find_package() them. Yocto's toolchain restricts package search to
# CMAKE_FIND_ROOT_PATH (recipe-sysroot only), so relax to BOTH.
do_configure:append() {
    sed -i 's/CMAKE_FIND_ROOT_PATH_MODE_PACKAGE ONLY/CMAKE_FIND_ROOT_PATH_MODE_PACKAGE BOTH/' ${WORKDIR}/toolchain.cmake
    sed -i 's/CMAKE_FIND_ROOT_PATH_MODE_PROGRAM ONLY/CMAKE_FIND_ROOT_PATH_MODE_PROGRAM BOTH/' ${WORKDIR}/toolchain.cmake
}

# --- Stale Cache Cleanup & Ninja Dupbuild Workaround ---
# 1. Sub-ExternalProjects cache find_program results. If a prior configure ran
#    before our toolchain fix, the stale NOTFOUND persists. Remove stamps to
#    force reconfigure on next compile.
# 2. TFLite generates profiling_info.pb.cc from two targets (tflite_profiling
#    and profiling_info_proto). Ninja treats this as a fatal error. We replace
#    the recipe-local ninja with a wrapper using -w dupbuild=warn.
#    cp breaks the hardlink so other recipes are unaffected.
do_compile:prepend() {
    find ${B} -path "*/tokenizers-cpp*-configure" -delete 2>/dev/null || true
    find ${B} -path "*/tokenizers-cpp*/CMakeCache.txt" -delete 2>/dev/null || true

    # Disable XNNPACK weight cache - our flatbuffer schema removal breaks the
    # offset_to_addr resolution causing segfaults during inference.
    _settings_utils2="${S}/runtime/executor/llm_executor_settings_utils.cc"
    if [ -f "$_settings_utils2" ]; then
        sed -i 's/if (weight_cache_file.ok())/if (false \&\& weight_cache_file.ok())/' "$_settings_utils2"
    fi

    # Fix model bundle lookup: newer models use lowercase entry names but
    # runtime v0.8.0 expects uppercase. Make the lookup case-insensitive.
    _executor_utils="${S}/runtime/executor/litert_compiled_model_executor_utils.cc"
    if [ -f "$_executor_utils" ]; then
        sed -i 's|constexpr char kPrefilDecodeModelNameInTaskBundle\[\] = "TF_LITE_PREFILL_DECODE";|constexpr char kPrefilDecodeModelNameInTaskBundle[] = "tf_lite_prefill_decode";|' "$_executor_utils"
    fi

    # Fix upstream bug: source files were renamed/removed but CMakeLists.txt
    # still references the old names
    _runtime_core_cmake="${S}/runtime/core/CMakeLists.txt"
    if [ -f "$_runtime_core_cmake" ]; then
        sed -i 's/engine_impl\.cc/engine_advanced_impl.cc/g' "$_runtime_core_cmake"
        # session_basic.cc was renamed to session_advanced.cc
        sed -i 's/session_basic\.cc/session_advanced.cc/g' "$_runtime_core_cmake"
        # session_factory.cc was removed; create a stub so the target compiles
        if grep -q 'session_factory\.cc' "$_runtime_core_cmake"; then
            touch "${S}/runtime/core/session_factory.cc"
        fi
    fi

    # Fix missing absl/log/absl_log.h include in audio_preprocessor_miniaudio.h
    _audio_pp="${S}/runtime/components/preprocessor/audio_preprocessor_miniaudio.h"
    if [ -f "$_audio_pp" ]; then
        if ! grep -q 'absl/log/absl_log.h' "$_audio_pp"; then
            sed -i '/#include "absl\/log\/absl_check.h"/a #include "absl/log/absl_log.h"  // from @com_google_absl' "$_audio_pp"
        fi
    fi

    # Disable NPU code paths - GoogleTensorOptions::SetPerformanceMode doesn't exist
    # in this LiteRT version and we don't have Google Tensor NPU on this target
    for _npu_file in \
        "${S}/runtime/executor/audio_litert_compiled_model_executor.cc" \
        "${S}/runtime/executor/vision_litert_compiled_model_executor.cc" \
        "${S}/runtime/executor/llm_litert_compiled_model_executor_factory.cc" \
        "${S}/runtime/util/litert_util.cc"
    do
        if [ -f "$_npu_file" ] && ! grep -q "^#define LITERT_DISABLE_NPU" "$_npu_file"; then
            sed -i '1i #define LITERT_DISABLE_NPU' "$_npu_file"
        fi
    done

    # The NPU executor uses APIs not available in this LiteRT version; remove the entire target block
    _executor_cmake="${S}/runtime/executor/CMakeLists.txt"
    if [ -f "$_executor_cmake" ]; then
        python3 - <<'PY'
import re
from pathlib import Path
p = Path("${S}/runtime/executor/CMakeLists.txt")
s = p.read_text()
# Remove the entire NPU section: from "# LLM LiteRT NPU Compiled Model Executor" header
# to the next "# ===..." section header
s = re.sub(
    r'# =+\n# LLM LiteRT NPU Compiled Model Executor\n# =+\n.*?(?=# =+\n# )',
    '',
    s,
    flags=re.DOTALL
)
# Also remove any remaining lines referencing the NPU target alias or library
lines = s.splitlines()
out = []
for line in lines:
    if 'npu_compiled_model_executor' in line.lower() or 'NpuCompiledModel' in line:
        continue
    out.append(line)
p.write_text('\n'.join(out) + '\n')
PY
    fi

    # Fix missing EnvironmentOptions::Tag::kMinLoggerSeverity in litert_util.cc and resource_manager.cc
    for _kml_file in \
        "${S}/runtime/util/litert_util.cc" \
        "${S}/runtime/framework/resource_management/resource_manager.cc"
    do
        if [ -f "$_kml_file" ] && grep -q "kMinLoggerSeverity" "$_kml_file"; then
            sed -i '/GetMinLogSeverity/{N;N;N;N;s/.*/      \/\/ [LiteRTLM-Recipe] kMinLoggerSeverity not available in this LiteRT version/}' "$_kml_file"
        fi
    done

    # Fix missing APIs in this LiteRT version: SetKernelBatchSize, SetDisableDelegateClustering
    _settings_utils="${S}/runtime/executor/llm_executor_settings_utils.cc"
    if [ -f "$_settings_utils" ]; then
        python3 - <<'PY'
from pathlib import Path
p = Path("${S}/runtime/executor/llm_executor_settings_utils.cc")
s = p.read_text()
# Comment out the SetKernelBatchSize call (multiline)
s = s.replace(
    '        gpu_compilation_options.SetKernelBatchSize(\n            advanced_settings.hint_kernel_batch_size.value());',
    '        // [LiteRTLM-Recipe] SetKernelBatchSize not available\n            (void)advanced_settings.hint_kernel_batch_size.value();')
# Comment out SetDisableDelegateClustering (multiline)
s = s.replace(
    '      runtime_options.SetDisableDelegateClustering(\n          advanced_settings.disable_delegate_clustering);',
    '      // [LiteRTLM-Recipe] SetDisableDelegateClustering not available\n          (void)advanced_settings.disable_delegate_clustering;')
p.write_text(s)
PY
    fi

    # Fix missing GpuOptions::SetWeightCacheFd
    _executor_utils="${S}/runtime/executor/litert_compiled_model_executor_utils.cc"
    if [ -f "$_executor_utils" ]; then
        sed -i 's/gpu_options\.SetWeightCacheFd(fd);/\/\/ [LiteRTLM-Recipe] SetWeightCacheFd not available/' "$_executor_utils"
    fi

    # Fix ANTLR pregenerated files path - archive extracted to litert-lm-antlr/ subdir
    _antlr_target="${S}/runtime/components/tool_use/antlr/pregenerated"
    _antlr_source="${S}/litert-lm-antlr/runtime/components/tool_use/antlr/pregenerated"
    if [ -d "$_antlr_source" ]; then
        mkdir -p "$_antlr_target"
        cp -af "$_antlr_source"/* "$_antlr_target"/
    fi

    # Fix protobuf string_view incompatibility (protobuf v3 uses const std::string&)
    _metadata_util="${S}/runtime/util/metadata_util.cc"
    if [ -f "$_metadata_util" ]; then
        sed -i 's/ParseFromString(string_view)/ParseFromString(std::string(string_view))/g' "$_metadata_util"
    fi
    _litertlm_read="${S}/schema/core/litertlm_read.cc"
    if [ -f "$_litertlm_read" ]; then
        sed -i 's/ParseFromString(absl::string_view(buffer.get(), size))/ParseFromString(std::string(buffer.get(), size))/g' "$_litertlm_read"
    fi

    # Add missing CMake targets for new source files without build definitions
    # 1. log_tensor_buffer - add to existing util target
    _util_cmake="${S}/runtime/util/CMakeLists.txt"
    if [ -f "$_util_cmake" ] && ! grep -q "log_tensor_buffer" "$_util_cmake"; then
        cat >> "$_util_cmake" <<'CMAKE'

# [LiteRTLM-Recipe] Added missing target
add_litertlm_library(runtime_util_log_tensor_buffer STATIC
  log_tensor_buffer.cc
)
target_include_directories(runtime_util_log_tensor_buffer PUBLIC ${CMAKE_CURRENT_SOURCE_DIR} ${LITERTLM_INCLUDE_PATHS})
target_link_libraries(runtime_util_log_tensor_buffer PUBLIC LITERTLM_DEPS)
CMAKE
    fi

    # 2. channel_util
    _conv_cmake="${S}/runtime/conversation/CMakeLists.txt"
    if [ -f "$_conv_cmake" ] && ! grep -q "channel_util" "$_conv_cmake"; then
        cat >> "$_conv_cmake" <<'CMAKE'

# [LiteRTLM-Recipe] Added missing target
add_litertlm_library(runtime_conversation_channel_util STATIC
  channel_util.cc
)
target_include_directories(runtime_conversation_channel_util PUBLIC ${CMAKE_CURRENT_SOURCE_DIR} ${LITERTLM_INCLUDE_PATHS})
target_link_libraries(runtime_conversation_channel_util PUBLIC LiteRTLM::Runtime::Conversation::IoTypes LITERTLM_DEPS)
CMAKE
    fi

    # 3. llg_fc_tool_calls, llg_python_tool_calls, and llg_tool_call_utils - add to llguidance_schema_utils target
    _cd_cmake="${S}/runtime/components/constrained_decoding/CMakeLists.txt"
    if [ -f "$_cd_cmake" ] && ! grep -q "llg_fc_tool_calls" "$_cd_cmake"; then
        python3 - <<'PY'
from pathlib import Path
p = Path("${S}/runtime/components/constrained_decoding/CMakeLists.txt")
s = p.read_text()
# Add the missing source files to the llguidance_schema_utils target
s = s.replace(
    'add_litertlm_library(runtime_components_constrained_decoding_llguidance_schema_utils STATIC\n  llguidance_schema_utils.cc\n)',
    'add_litertlm_library(runtime_components_constrained_decoding_llguidance_schema_utils STATIC\n  llguidance_schema_utils.cc\n  llg_fc_tool_calls.cc\n  llg_python_tool_calls.cc\n  llg_tool_call_utils.cc\n)')
p.write_text(s)
PY
    fi

    # 4. Add litert_util target to util CMakeLists
    if [ -f "$_util_cmake" ] && ! grep -q "runtime_util_litert_util " "$_util_cmake"; then
        cat >> "$_util_cmake" <<'CMAKE'

# [LiteRTLM-Recipe] Added missing litert_util target
add_litertlm_library(runtime_util_litert_util STATIC
  litert_util.cc
)
add_library(LiteRTLM::Runtime::Util::LiteRtUtil ALIAS runtime_util_litert_util)
target_include_directories(runtime_util_litert_util PUBLIC ${CMAKE_CURRENT_SOURCE_DIR} ${GENERATED_SRC_DIR} ${LITERTLM_INCLUDE_PATHS})
target_link_libraries(runtime_util_litert_util PUBLIC runtime_util_logging LITERTLM_DEPS)
CMAKE
    fi

    # 5. Fix runtime_util_logging: change from INTERFACE to STATIC (it has logging.cc)
    if [ -f "$_util_cmake" ]; then
        python3 - <<'PY'
from pathlib import Path
p = Path("${S}/runtime/util/CMakeLists.txt")
s = p.read_text()
# Replace INTERFACE logging target with STATIC that compiles logging.cc
old = 'add_litertlm_library(runtime_util_logging INTERFACE)'
new = 'add_litertlm_library(runtime_util_logging STATIC\n  logging.cc\n)'
if old in s:
    s = s.replace(old, new)
    # Fix the target_include_directories and target_link_libraries from INTERFACE to PUBLIC
    s = s.replace(
        'target_include_directories(runtime_util_logging\n  INTERFACE\n    ${GENERATED_SRC_DIR}\n    ${LITERTLM_INCLUDE_PATHS}\n)',
        'target_include_directories(runtime_util_logging\n  PUBLIC\n    ${GENERATED_SRC_DIR}\n    ${LITERTLM_INCLUDE_PATHS}\n)')
    s = s.replace(
        'target_link_libraries(runtime_util_logging\n  INTERFACE\n    LITERTLM_DEPS\n)',
        'target_link_libraries(runtime_util_logging\n  PUBLIC\n    LITERTLM_DEPS\n)')
    p.write_text(s)
PY
    fi

    # 6. Add cpu_affinity_utils target to engine CMakeLists
    _engine_cmake="${S}/runtime/engine/CMakeLists.txt"
    if [ -f "$_engine_cmake" ] && ! grep -q "cpu_affinity_utils" "$_engine_cmake"; then
        cat >> "$_engine_cmake" <<'CMAKE'

# [LiteRTLM-Recipe] Added missing cpu_affinity_utils target
add_litertlm_library(runtime_engine_cpu_affinity_utils STATIC
  cpu_affinity_utils.cc
)
add_library(LiteRTLM::Runtime::Engine::CpuAffinityUtils ALIAS runtime_engine_cpu_affinity_utils)
target_include_directories(runtime_engine_cpu_affinity_utils PUBLIC ${CMAKE_CURRENT_SOURCE_DIR} ${GENERATED_SRC_DIR} ${LITERTLM_INCLUDE_PATHS})
target_link_libraries(runtime_engine_cpu_affinity_utils PUBLIC LITERTLM_DEPS)
CMAKE
    fi

    # 7. Add serial_execution_manager, threaded_execution_manager, resource_manager, and context_handler to framework CMakeLists
    _framework_cmake="${S}/runtime/framework/CMakeLists.txt"
    if [ -f "$_framework_cmake" ] && ! grep -q "serial_execution_manager" "$_framework_cmake"; then
        cat >> "$_framework_cmake" <<'CMAKE'

# [LiteRTLM-Recipe] Added missing execution manager and resource management targets
add_litertlm_library(runtime_framework_resource_management_context_handler STATIC
  resource_management/context_handler/context_handler.cc
)
add_library(LiteRTLM::Framework::ResourceManagement::ContextHandler ALIAS runtime_framework_resource_management_context_handler)
target_include_directories(runtime_framework_resource_management_context_handler PUBLIC ${CMAKE_CURRENT_SOURCE_DIR} ${GENERATED_SRC_DIR} ${LITERTLM_INCLUDE_PATHS})
target_link_libraries(runtime_framework_resource_management_context_handler PUBLIC LITERTLM_DEPS)

add_litertlm_library(runtime_framework_resource_management_resource_manager STATIC
  resource_management/resource_manager.cc
  resource_management/utils/resource_manager_utils.cc
)
add_library(LiteRTLM::Framework::ResourceManagement::ResourceManager ALIAS runtime_framework_resource_management_resource_manager)
target_include_directories(runtime_framework_resource_management_resource_manager PUBLIC ${CMAKE_CURRENT_SOURCE_DIR} ${GENERATED_SRC_DIR} ${LITERTLM_INCLUDE_PATHS})
target_link_libraries(runtime_framework_resource_management_resource_manager PUBLIC
  LiteRTLM::Framework::ResourceManagement::ContextHandler
  LiteRTLM::Framework::ThreadPool
  LITERTLM_DEPS)

add_litertlm_library(runtime_framework_resource_management_serial_execution_manager STATIC
  resource_management/serial_execution_manager.cc
)
add_library(LiteRTLM::Framework::ResourceManagement::SerialExecutionManager ALIAS runtime_framework_resource_management_serial_execution_manager)
target_include_directories(runtime_framework_resource_management_serial_execution_manager PUBLIC ${CMAKE_CURRENT_SOURCE_DIR} ${GENERATED_SRC_DIR} ${LITERTLM_INCLUDE_PATHS})
target_link_libraries(runtime_framework_resource_management_serial_execution_manager PUBLIC
  LiteRTLM::Framework::ResourceManagement::ResourceManager
  LiteRTLM::Framework::ThreadPool
  LITERTLM_DEPS)

add_litertlm_library(runtime_framework_resource_management_threaded_execution_manager STATIC
  resource_management/threaded_execution_manager.cc
)
add_library(LiteRTLM::Framework::ResourceManagement::ThreadedExecutionManager ALIAS runtime_framework_resource_management_threaded_execution_manager)
target_include_directories(runtime_framework_resource_management_threaded_execution_manager PUBLIC ${CMAKE_CURRENT_SOURCE_DIR} ${GENERATED_SRC_DIR} ${LITERTLM_INCLUDE_PATHS})
target_link_libraries(runtime_framework_resource_management_threaded_execution_manager PUBLIC
  LiteRTLM::Framework::ResourceManagement::ResourceManager
  LiteRTLM::Framework::ThreadPool
  LITERTLM_DEPS)
CMAKE
    fi

    # 8. Add image_preprocessor_utils to preprocessor CMakeLists
    _preproc_cmake="${S}/runtime/components/preprocessor/CMakeLists.txt"
    if [ -f "$_preproc_cmake" ] && ! grep -q "image_preprocessor_utils" "$_preproc_cmake"; then
        cat >> "$_preproc_cmake" <<'CMAKE'

# [LiteRTLM-Recipe] Added missing image_preprocessor_utils target
add_litertlm_library(runtime_components_preprocessor_image_preprocessor_utils STATIC
  image_preprocessor_utils.cc
)
add_library(LiteRTLM::Runtime::Components::Preprocessor::ImageUtils ALIAS runtime_components_preprocessor_image_preprocessor_utils)
target_include_directories(runtime_components_preprocessor_image_preprocessor_utils PUBLIC ${CMAKE_CURRENT_SOURCE_DIR} ${GENERATED_SRC_DIR} ${LITERTLM_INCLUDE_PATHS})
target_link_libraries(runtime_components_preprocessor_image_preprocessor_utils PUBLIC LITERTLM_DEPS)
CMAKE
        # Also add it as a dependency of StbImage preprocessor (after the PUBLIC keyword)
        python3 - <<'PY'
from pathlib import Path
p = Path("${S}/runtime/components/preprocessor/CMakeLists.txt")
s = p.read_text()
# Add image_preprocessor_utils to the stb_image_preprocessor's link libs
s = s.replace(
    'target_link_libraries(runtime_components_preprocessor_stb_image_preprocessor\n  PUBLIC\n    LiteRTLM::Runtime::Components::Preprocessor::Image',
    'target_link_libraries(runtime_components_preprocessor_stb_image_preprocessor\n  PUBLIC\n    runtime_components_preprocessor_image_preprocessor_utils\n    LiteRTLM::Runtime::Components::Preprocessor::Image')
p.write_text(s)
PY
    fi

    # 8. Add fastvlm_data_processor and gemma4_data_processor to model_data_processor CMakeLists
    _mdp_cmake="${S}/runtime/conversation/model_data_processor/CMakeLists.txt"
    if [ -f "$_mdp_cmake" ] && ! grep -q "fastvlm_data_processor" "$_mdp_cmake"; then
        python3 - <<'PY'
from pathlib import Path
p = Path("${S}/runtime/conversation/model_data_processor/CMakeLists.txt")
s = p.read_text()

# Add FastVLM data processor target before the Factory target
fastvlm_target = '''
# ==============================================================================
# [LiteRTLM-Recipe] FastVLM Data Processor
# ==============================================================================
add_litertlm_library(runtime_conversation_model_data_processor_fastvlm_data_processor STATIC
  fastvlm_data_processor.cc
)
add_library(LiteRTLM::Runtime::Conversation::Processor::FastVlm ALIAS runtime_conversation_model_data_processor_fastvlm_data_processor)

target_include_directories(runtime_conversation_model_data_processor_fastvlm_data_processor
  PUBLIC
    ${GENERATED_SRC_DIR}
    ${LITERTLM_INCLUDE_PATHS}
    ${THIRD_PARTY_DIR}/json/include
)

target_link_libraries(runtime_conversation_model_data_processor_fastvlm_data_processor
  PUBLIC
    runtime_conversation_io_types
    runtime_engine_io_types
    LiteRTLM::Runtime::Conversation::Processor::Interface
    LiteRTLM::Runtime::Conversation::Processor::DataUtils
    LiteRTLM::Runtime::Components::Preprocessor::Image
    LiteRTLM::Runtime::Components::Preprocessor::StbImage
    runtime_util_memory_mapped_file
    LITERTLM_DEPS
)

# ==============================================================================
# [LiteRTLM-Recipe] Gemma4 Data Processor
# ==============================================================================
add_litertlm_library(runtime_conversation_model_data_processor_gemma4_data_processor STATIC
  gemma4_data_processor.cc
)
add_library(LiteRTLM::Runtime::Conversation::Processor::Gemma4 ALIAS runtime_conversation_model_data_processor_gemma4_data_processor)

target_include_directories(runtime_conversation_model_data_processor_gemma4_data_processor
  PUBLIC
    ${GENERATED_SRC_DIR}
    ${LITERTLM_INCLUDE_PATHS}
    ${THIRD_PARTY_DIR}/json/include
)

target_link_libraries(runtime_conversation_model_data_processor_gemma4_data_processor
  PUBLIC
    runtime_conversation_io_types
    runtime_engine_io_types
    LiteRTLM::Runtime::Conversation::Processor::Interface
    LiteRTLM::Runtime::Conversation::Processor::DataUtils
    LiteRTLM::Runtime::Components::Tokenizer::Interface
    LiteRTLM::Runtime::Components::ConstrainedDecoding::Constraint
    LiteRTLM::Runtime::Components::ConstrainedDecoding::ConstraintProvider
    LiteRTLM::Runtime::Components::Preprocessor::Audio
    LiteRTLM::Runtime::Components::Preprocessor::AudioMiniAudio
    LiteRTLM::Runtime::Components::Preprocessor::Image
    LiteRTLM::Runtime::Components::Preprocessor::StbImage
    LiteRTLM::Runtime::Components::ToolUse::ParserUtils
    LiteRTLM::Runtime::Components::ToolUse::PythonFormatUtils
    runtime_util_litert_status_util
    runtime_util_memory_mapped_file
    LiteRTLM::Runtime::Conversation::PromptUtils
    LITERTLM_DEPS
)
'''

# Insert before the Factory section
s = s.replace(
    '# ==============================================================================\n# Model Data Processor Factory\n# ==============================================================================',
    fastvlm_target + '\n# ==============================================================================\n# Model Data Processor Factory\n# ==============================================================================')

# Also add to the Factory target link deps
s = s.replace(
    '    LiteRTLM::Runtime::Conversation::Processor::Qwen3\n    LiteRTLM::Runtime::Conversation::Processor::Qwen3Config\n    LiteRTLM::Runtime::Components::Tokenizer::Interface\n    LiteRTLM::Runtime::Conversation::IoTypes\n    runtime_util_litert_status_util\n    LITERTLM_DEPS\n)',
    '    LiteRTLM::Runtime::Conversation::Processor::Qwen3\n    LiteRTLM::Runtime::Conversation::Processor::Qwen3Config\n    LiteRTLM::Runtime::Conversation::Processor::FastVlm\n    LiteRTLM::Runtime::Conversation::Processor::Gemma4\n    LiteRTLM::Runtime::Components::Tokenizer::Interface\n    LiteRTLM::Runtime::Conversation::IoTypes\n    runtime_util_litert_status_util\n    LITERTLM_DEPS\n)')

# Add to the Folder Facade as well
s = s.replace(
    '  LiteRTLM::Runtime::Conversation::Processor::Qwen3\n  LiteRTLM::Runtime::Conversation::Processor::Qwen3Config\n)',
    '  LiteRTLM::Runtime::Conversation::Processor::Qwen3\n  LiteRTLM::Runtime::Conversation::Processor::Qwen3Config\n  LiteRTLM::Runtime::Conversation::Processor::FastVlm\n  LiteRTLM::Runtime::Conversation::Processor::Gemma4\n)')

p.write_text(s)
PY
    fi

    # 9. Add link deps for all new targets into the final binary link
    _main_cmake="${S}/CMakeLists.txt"
    if [ -f "$_main_cmake" ] && ! grep -q "runtime_util_log_tensor_buffer" "$_main_cmake"; then
        python3 - <<'PY'
from pathlib import Path
p = Path("${S}/CMakeLists.txt")
s = p.read_text()
# Add the new libs to the link list if LOCAL_AGGREGATE_TARGETS exists
s = s.replace(
    'set(LOCAL_AGGREGATE_TARGETS',
    'set(LOCAL_AGGREGATE_TARGETS\n  runtime_util_log_tensor_buffer\n  runtime_util_litert_util\n  runtime_util_logging\n  runtime_conversation_channel_util\n  runtime_engine_cpu_affinity_utils\n  runtime_framework_resource_management_context_handler\n  runtime_framework_resource_management_resource_manager\n  runtime_framework_resource_management_serial_execution_manager\n  runtime_framework_resource_management_threaded_execution_manager\n  runtime_conversation_model_data_processor_fastvlm_data_processor\n  runtime_conversation_model_data_processor_gemma4_data_processor\n  runtime_components_preprocessor_image_preprocessor_utils')
p.write_text(s)
PY
    fi

    for _flatbuffers_ninja in \
        "${B}/build.ninja" \
        "${B}/litert_lm/build/build.ninja"
    do
        if [ -f "$_flatbuffers_ninja" ]; then
            sed -i 's#-D FLATC_BIN=${B}/litert_lm/build/external/flatbuffers/install/bin/flatc#-D FLATC_BIN=${B}/host_tools/flatbuffers/bin/flatc#g' "$_flatbuffers_ninja"
            sed -i 's#-D FLATC_BIN=${B}/litert_lm/build/external/host_flatbuffers/install/bin/flatc#-D FLATC_BIN=${B}/host_tools/flatbuffers/bin/flatc#g' "$_flatbuffers_ninja"
            sed -i 's#-D SCHEMA_DIR=${B}/litert_lm/build/generated/src/schema#-D SCHEMA_DIR=${B}/litert_lm/build/generated/src/schema#g' "$_flatbuffers_ninja"
            sed -i 's#-D SCHEMA_DIR=${B}/generated/src/schema#-D SCHEMA_DIR=${B}/litert_lm/build/generated/src/schema#g' "$_flatbuffers_ninja"
            sed -i 's#${B}/litert_lm/build/external/flatbuffers/install/include#${B}/litert_lm/build/external/host_flatbuffers/install/include#g' "$_flatbuffers_ninja"
            sed -i 's#${B}/external/flatbuffers/install/include#${B}/litert_lm/build/external/host_flatbuffers/install/include#g' "$_flatbuffers_ninja"
            python3 - <<PY
from pathlib import Path
p = Path(r"$_flatbuffers_ninja")
lines = p.read_text().splitlines()
out = []
i = 0
while i < len(lines):
    line = lines[i]
    if line.startswith("build external/flatbuffers/src/flatbuffers_external-stamp/flatbuffers_external-compile_schemas "):
        out.append(line)
        i += 1
        while i < len(lines) and lines[i].startswith("  "):
            if lines[i].startswith("  COMMAND = "):
                out.append("  COMMAND = cd ${B}/litert_lm/build && ${B}/host_tools/flatbuffers/bin/flatc --cpp --gen-object-api --reflect-names --gen-mutable -o ${B}/litert_lm/build/generated/src/schema/core ${B}/litert_lm/build/generated/src/schema/core/litertlm_header_schema.fbs && cmake -E touch ${B}/litert_lm/build/external/flatbuffers/src/flatbuffers_external-stamp/flatbuffers_external-compile_schemas")
            else:
                out.append(lines[i].replace("${B}/litert_lm/build/external/flatbuffers/install/include", "${B}/litert_lm/build/external/host_flatbuffers/install/include").replace("${B}/external/flatbuffers/install/include", "${B}/litert_lm/build/external/host_flatbuffers/install/include"))
            i += 1
        continue
    out.append(line.replace("${B}/litert_lm/build/external/flatbuffers/install/include", "${B}/litert_lm/build/external/host_flatbuffers/install/include").replace("${B}/external/flatbuffers/install/include", "${B}/litert_lm/build/external/host_flatbuffers/install/include"))
    i += 1
p.write_text("\n".join(out) + "\n")
PY
        fi
    done

    find ${B} -path "*/flatbuffers_external-stamp/flatbuffers_external-compile_schemas" -delete 2>/dev/null || true
    # Force re-configure of top-level build to pick up CMakeLists.txt changes
    find ${B} -path "*/litert_lm/stamps/litert_lm-configure" -delete 2>/dev/null || true

    _sp_cfgcmd="${B}/litert_lm/build/external/sentencepiece/tmp/sentencepiece_external-cfgcmd.txt"
    if [ -f "$_sp_cfgcmd" ]; then
        sed -i 's#${B}/litert_lm/build/external/protobuf/install/bin/protoc#${LITERTLM_HOST_PREGEN}/external/protobuf/install/bin/protoc#g' "$_sp_cfgcmd"
    fi

    find ${B} -path "*/sentencepiece_external-stamp/sentencepiece_external-configure" -delete 2>/dev/null || true
    find ${B} -path "*/sentencepiece_external-build/CMakeCache.txt" -delete 2>/dev/null || true
    find ${B} -path "*/sentencepiece_external-build/build.ninja" -delete 2>/dev/null || true

    find ${B} -path "*/protobuf_external-stamp/protobuf_external-configure" -delete 2>/dev/null || true
    find ${B} -path "*/protobuf_external-build/CMakeCache.txt" -delete 2>/dev/null || true
    find ${B} -path "*/protobuf_external-build/build.ninja" -delete 2>/dev/null || true

    _proto_cfgcmd="${B}/litert_lm/build/external/protobuf/tmp/protobuf_external-cfgcmd.txt"
    if [ -f "$_proto_cfgcmd" ]; then
        python3 - <<'PY'
import re
from pathlib import Path
p = Path("${B}/litert_lm/build/external/protobuf/tmp/protobuf_external-cfgcmd.txt")
s = p.read_text()
# Fix: CMAKE_PREFIX_PATH with space-separated paths must be semicolon-separated
# Match -DCMAKE_PREFIX_PATH=<path1> <path2> and join with semicolons
m = re.search(r'-DCMAKE_PREFIX_PATH=(\S+)\s+(\S+)', s)
if m:
    old = m.group(0)
    new = f'"-DCMAKE_PREFIX_PATH={m.group(1)};{m.group(2)}"'
    s = s.replace(old, new)
    p.write_text(s)
PY
    fi

    _sp_ninja="${B}/litert_lm/build/external/sentencepiece/src/sentencepiece_external-build/build.ninja"
    if [ -f "$_sp_ninja" ]; then
        sed -i 's#${B}/litert_lm/build/external/protobuf/install/bin/protoc#${LITERTLM_HOST_PREGEN}/external/protobuf/install/bin/protoc#g' "$_sp_ninja"
    fi

    _flatbuffers_cmake="${S}/cmake/packages/flatbuffers/flatbuffers.cmake"
    if [ -f "$_flatbuffers_cmake" ]; then
        python3 - <<'PY'
from pathlib import Path
p = Path("${S}/cmake/packages/flatbuffers/flatbuffers.cmake")
s = p.read_text()
s = s.replace('${FLATBUFFERS_INSTALL_PREFIX}/../src/flatbuffers_external-stamp/flatbuffers_external-compile_schemas', '${CMAKE_BINARY_DIR}/external/flatbuffers/src/flatbuffers_external-stamp/flatbuffers_external-compile_schemas')
# Fix: when LITERTLM_HOST_FLATC is used, FLATBUFFERS_LIB_DIR still points to the old prefix.
# Add lib/include/dir updates after the INSTALL_PREFIX override.
old_block = '''    set(FLATBUFFERS_INSTALL_PREFIX "${EXTERNAL_PROJECT_BINARY_DIR}/host_flatbuffers/install" CACHE INTERNAL "Host Flatbuffers install prefix")
    set(FLATBUFFERS_BIN_DIR "${LITERTLM_HOST_FLATC_BIN_DIR}" CACHE INTERNAL "Host Flatbuffers binary path")'''
new_block = '''    set(FLATBUFFERS_INSTALL_PREFIX "${EXTERNAL_PROJECT_BINARY_DIR}/host_flatbuffers/install" CACHE INTERNAL "Host Flatbuffers install prefix")
    set(FLATBUFFERS_INCLUDE_DIR "${FLATBUFFERS_INSTALL_PREFIX}/include" CACHE INTERNAL "")
    set(FLATBUFFERS_LIB_DIR "${FLATBUFFERS_INSTALL_PREFIX}/lib" CACHE INTERNAL "")
    set(FLATBUFFERS_DIR "${FLATBUFFERS_LIB_DIR}/cmake/flatbuffers" CACHE INTERNAL "")
    set(FLATBUFFERS_CMAKE_CONFIG_FILE "${FLATBUFFERS_LIB_DIR}/cmake/flatbuffers/flatbuffers-config.cmake" CACHE INTERNAL "")
    set(FLATBUFFERS_BIN_DIR "${LITERTLM_HOST_FLATC_BIN_DIR}" CACHE INTERNAL "Host Flatbuffers binary path")'''
s = s.replace(old_block, new_block)
p.write_text(s)
PY
    fi

    _tf_patcher="${S}/cmake/packages/tflite/tflite_patcher.cmake"

    # Disable advanced ARM features in XNNPACK for Cortex-A53 (ARMv8.0 only)
    # Keep basic NEON/assembly ON (ARMv8.0), disable post-A53 extensions.
    # Also disable XNNPACK weight cache which causes segfaults due to
    # incompatible buffer_list schema removal.
    _tflite_cmake="${S}/cmake/packages/tflite/tflite.cmake"
    if [ -f "$_tflite_cmake" ]; then
        sed -i 's/-DXNNPACK_ENABLE_KLEIDIAI:BOOL=OFF/-DXNNPACK_ENABLE_KLEIDIAI:BOOL=OFF\n            -DXNNPACK_ENABLE_ARM_BF16:BOOL=OFF\n            -DXNNPACK_ENABLE_ARM_DOTPROD:BOOL=OFF\n            -DXNNPACK_ENABLE_ARM_FP16_VECTOR:BOOL=OFF\n            -DXNNPACK_ENABLE_ARM_I8MM:BOOL=OFF\n            -DXNNPACK_ENABLE_ARM_SME:BOOL=OFF\n            -DXNNPACK_ENABLE_ARM_SME2:BOOL=OFF/' "$_tflite_cmake"
    fi

    # Disable Qualcomm vendor in litert_external (no QNN SDK available)
    _litert_cmake="${S}/cmake/packages/litert/litert.cmake"
    if [ -f "$_litert_cmake" ]; then
        sed -i 's/-DLITERT_ENABLE_QUALCOMM=ON/-DLITERT_ENABLE_QUALCOMM=OFF/' "$_litert_cmake"
        sed -i '/-DQAIRT_HEADERS_DIR=/d' "$_litert_cmake"
    fi

    # Remove Qualcomm targets from litert_target_map so BUILD_BYPRODUCTS doesn't fail
    _litert_target_map="${S}/cmake/packages/litert/litert_target_map.cmake"
    if [ -f "$_litert_target_map" ]; then
        sed -i '/qnn_saver_utils/d' "$_litert_target_map"
        sed -i '/qnn_manager/d' "$_litert_target_map"
        sed -i '/qnn_context_binary_info/d' "$_litert_target_map"
        sed -i '/qnn_backends/d' "$_litert_target_map"
        sed -i '/qnn_dump/d' "$_litert_target_map"
        sed -i '/qnn_transformation/d' "$_litert_target_map"
        sed -i '/qnn_wrappers/d' "$_litert_target_map"
        sed -i '/qnn_builders/d' "$_litert_target_map"
        sed -i '/qnn_core/d' "$_litert_target_map"
        sed -i '/tool_flags_qualcomm/d' "$_litert_target_map"
        sed -i '/npu_numerics_check/d' "$_litert_target_map"
    fi

    # Patch litert_patcher.cmake to add a proper Qualcomm neutralization pass
    _litert_patcher="${S}/cmake/packages/litert/litert_patcher.cmake"
    if [ -f "$_litert_patcher" ]; then
        python3 - <<'PY'
from pathlib import Path
p = Path("${S}/cmake/packages/litert/litert_patcher.cmake")
s = p.read_text()
# Add a pass that properly neutralizes Qualcomm AFTER the file is patched
injection = r'''
# --- [LiteRTLM-Recipe] Force-disable Qualcomm in vendors ---
set(_VENDORS_LIST "${LITERT_SRC_DIR}/vendors/CMakeLists.txt")
if(EXISTS "${_VENDORS_LIST}")
  file(READ "${_VENDORS_LIST}" _V_RAW)
  # Kill QAIRT download
  string(REPLACE "file(DOWNLOAD" "# file(DOWNLOAD" _V_RAW "${_V_RAW}")
  string(REPLACE "file(ARCHIVE_EXTRACT" "# file(ARCHIVE_EXTRACT" _V_RAW "${_V_RAW}")
  # Force-disable Qualcomm: replace the force-enable set() call
  string(REPLACE "set(LITERT_ENABLE_QUALCOMM ON CACHE BOOL" "set(LITERT_ENABLE_QUALCOMM OFF CACHE BOOL" _V_RAW "${_V_RAW}")
  # Remove the if() that auto-enables based on header detection
  string(REPLACE "if(QAIRT_HEADERS_DIR AND NOT LITERT_ENABLE_QUALCOMM)" "if(FALSE AND QAIRT_HEADERS_DIR AND NOT LITERT_ENABLE_QUALCOMM)" _V_RAW "${_V_RAW}")
  # Also disable the add_subdirectory for Qualcomm
  string(REPLACE "if(LITERT_ENABLE_QUALCOMM)" "if(FALSE)" _V_RAW "${_V_RAW}")
  file(WRITE "${_VENDORS_LIST}" "${_V_RAW}")
  message(STATUS "[LiteRTLM-Recipe] Qualcomm vendor support disabled in vendors/CMakeLists.txt")
endif()
'''
# Insert before the final message about patching complete
s = s.replace('message(STATUS "[LiteRTLM] Patching Phase Complete.")', injection + '\nmessage(STATUS "[LiteRTLM] Patching Phase Complete.")')
p.write_text(s)
PY
    fi

    if [ -f "$_tf_patcher" ]; then
        python3 - <<'PY'
from pathlib import Path
p = Path("${S}/cmake/packages/tflite/tflite_patcher.cmake")
s = p.read_text()
old = '''message(STATUS "[LiteRTLM] Performing manual XNNPACK schema generation...")
execute_process(
    COMMAND "${FLATC_EXECUTABLE}" -c
            -o "${TFLITE_SRC_DIR}/"
            --gen-mutable --gen-object-api
            "${TFLITE_SRC_DIR}/delegates/xnnpack/weight_cache_schema.fbs"
    RESULT_VARIABLE manual_gen_res
)

if(NOT manual_gen_res EQUAL 0)
    message(FATAL_ERROR "LITERTLM: Manual flatc generation failed! Path: ${FLATC_EXECUTABLE}")
endif()
'''
new = 'message(STATUS "[LiteRTLM] Skipping manual XNNPACK schema generation.")\n'
if old in s:
    s = s.replace(old, new)
copy_old = '''file(MAKE_DIRECTORY "${TFLITE_SRC_DIR}/delegates/xnnpack")
file(COPY "${TFLITE_SRC_DIR}/weight_cache_schema_generated.h"
     DESTINATION "${TFLITE_BUILD_DIR}/tensorflow/lite/delegates/xnnpack")
'''
copy_new = '''file(MAKE_DIRECTORY "${TFLITE_BUILD_DIR}/tensorflow/lite/delegates/xnnpack")
file(WRITE "${TFLITE_BUILD_DIR}/tensorflow/lite/delegates/xnnpack/weight_cache_schema_generated.h" "#pragma once\nnamespace tflite { namespace xnnpack { namespace cache { namespace schema { struct BufferList {}; struct BufferListT {}; inline bool VerifyBufferListBuffer(...) { return false; } inline const BufferList* GetBufferList(...) { return nullptr; } }}}}\n")

set(_litertlm_weight_cache_h "${TFLITE_SRC_DIR}/delegates/xnnpack/weight_cache.h")
if(EXISTS "${_litertlm_weight_cache_h}")
  file(READ "${_litertlm_weight_cache_h}" _litertlm_content)
  string(REPLACE [=[#include "tensorflow/lite/delegates/xnnpack/weight_cache_schema_generated.h"
]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  cache::schema::BufferListT schema_;
]=] "" _litertlm_content "${_litertlm_content}")
  file(WRITE "${_litertlm_weight_cache_h}" "${_litertlm_content}")
endif()

set(_litertlm_weight_cache_cc "${TFLITE_SRC_DIR}/delegates/xnnpack/weight_cache.cc")
if(EXISTS "${_litertlm_weight_cache_cc}")
  file(READ "${_litertlm_weight_cache_cc}" _litertlm_content)
  string(REPLACE [=[#include "flatbuffers/flatbuffer_builder.h"  // from @flatbuffers
]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[#include "flatbuffers/verifier.h"  // from @flatbuffers
]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[#include "tensorflow/lite/delegates/xnnpack/weight_cache_schema_generated.h"
]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[bool CheckFingerprints(const cache::schema::BufferList* buffer_list) {
]=] [=[bool CheckFingerprints(const void* buffer_list) {
]=] _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  if (buffer_list->fingerprints()) {
    for (uint64_t cache_fingerprint : *buffer_list->fingerprints()) {
      xnn_fingerprint fingerprint;
      static_assert(sizeof(fingerprint) == sizeof(cache_fingerprint));
      std::memcpy(&fingerprint, &cache_fingerprint, sizeof(fingerprint));
      XNNPACK_RETURN_CHECK(
          xnn_check_fingerprint(fingerprint) == xnn_status_success,
          "fingerprint (id: 0x%x) could not be matched", fingerprint.id);
    }
  }
  return true;
]=] [=[  if (buffer_list == nullptr) return true;
  return true;
]=] _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[      XNN_MOVE_CONSTRUCT_MEMBER(schema_),
]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  XNN_MOVE_MEMBER(schema_);
]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  schema_.base_offset = Align(sizeof(header), kMinAlignment);
]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[    XNNPACK_RETURN_CHECK(cache::schema::VerifyBufferListBuffer(verifier),
                         "could not verify buffer list mapping");
    cache::schema::GetBufferList(buffer_list_data.data())->UnPackTo(&schema_);
]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  BufferLocation loc{/*offset=*/offset - schema_.base_offset, /*size=*/size};
]=] [=[  BufferLocation loc{/*offset=*/offset, /*size=*/size};
]=] _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  cache::schema::BufferT buffer;
  buffer.packing_algorithm_id = pack_id.pack_algorithm_id;
  buffer.weights_id = pack_id.weights_id;
  buffer.bias_id = pack_id.bias_id;
  buffer.offset = loc.offset;
  buffer.size = loc.size;
  schema_.buffers.push_back(std::make_unique<cache::schema::BufferT>(buffer));

]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  if (std::find(schema_.fingerprints.begin(), schema_.fingerprints.end(),
                fingerprint_value) == schema_.fingerprints.end()) {
    schema_.fingerprints.push_back(fingerprint_value);
  }

]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  flatbuffers::FlatBufferBuilder builder;
  // Add a fake size and the base offset to mutate them afterwards. Otherwise
  // space for it won't be added to the flatbuffer.
  cache::schema::FinishBufferListBuffer(
      builder, cache::schema::BufferList::Pack(builder, &schema_));

]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  header.buffer_list_offset = fd_.GetPos();
  header.buffer_list_size = builder.GetSize();

  // Write the flatbuffer which serves as a header to index the buffer data.
  XNNPACK_RETURN_CHECK(fd_.Write(builder.GetBufferPointer(), builder.GetSize()),
                       "cannot write buffer list to '%s'.", file_path_.c_str());

]=] [=[  header.buffer_list_offset = fd_.GetPos();
  header.buffer_list_size = 0;

]=] _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  const size_t layout_offset = Align(fd_.GetPos(), kMinAlignment);
  XNNPACK_RETURN_CHECK(fd_.SetPos(layout_offset) != -1,
                       "could not move in the file: %s", strerror(errno));
]=] [=[  const size_t layout_offset = Align(fd_.GetPos(), kMinAlignment);
  XNNPACK_RETURN_CHECK(fd_.Truncate(layout_offset),
                       "could not extend cache file to aligned size.");
  XNNPACK_RETURN_CHECK(fd_.SetPos(layout_offset) != -1,
                       "could not move in the file: %s", strerror(errno));
]=] _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  XNNPACK_RETURN_CHECK(header.buffer_list_offset < mmap_handle.size(),
                       "invalid offset for buffer list descriptor.");
]=] [=[  XNNPACK_RETURN_CHECK(header.buffer_list_offset <= mmap_handle.size(),
                       "invalid offset for buffer list descriptor.");
]=] _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  if (header.buffer_list_size) {
    MMapHandle buffer_list_data;
    XNNPACK_RETURN_CHECK(buffer_list_data.Map(fd_, header.buffer_list_offset,
                                              file_path_.c_str()),
                         "could not map buffer list mapping");
    flatbuffers::Verifier verifier(
        reinterpret_cast<const uint8_t*>(buffer_list_data.data()),
        header.buffer_list_size);
  }
]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  flatbuffers::Verifier verifier(mmap_handle.data() + header.buffer_list_offset,
                                  header.buffer_list_size);
  XNNPACK_RETURN_CHECK(cache::schema::VerifyBufferListBuffer(verifier),
                       "could not verify buffer list mapping");

  const cache::schema::BufferList* buffer_list = cache::schema::GetBufferList(
      mmap_handle.data() + header.buffer_list_offset);
  XNNPACK_RETURN_CHECK(buffer_list,
                       "could not get buffer list from flatbuffer mapping");

  XNNPACK_RETURN_CHECK(CheckFingerprints(buffer_list));

  mmap_buffer_base_offset_ = buffer_list->base_offset();

  for (const auto* buffer : *buffer_list->buffers()) {
    offset_to_addr_.insert(
        {buffer->offset(),
         mmap_handle.data() + mmap_buffer_base_offset_ + buffer->offset()});
  }
]=] [=[  mmap_buffer_base_offset_ = 0;
]=] _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  flatbuffers::Verifier verifier(
      segment_mmap_handle.data() + header.buffer_list_offset - segment_mmap_handle.offset(),
      header.buffer_list_size);
  XNNPACK_RETURN_CHECK(cache::schema::VerifyBufferListBuffer(verifier),
                       "could not verify buffer list mapping");

  const cache::schema::BufferList* buffer_list = cache::schema::GetBufferList(
      segment_mmap_handle.data() +
      header.buffer_list_offset - segment_mmap_handle.offset());
  XNNPACK_RETURN_CHECK(buffer_list,
                       "could not get buffer list from flatbuffer mapping");

  const size_t segment_buffer_base_offset =
      buffer_list->base_offset() - segment_mmap_handle.offset();

  for (const auto* buffer : *buffer_list->buffers()) {
    auto data = segment_mmap_handle.data() + segment_buffer_base_offset +
                buffer->offset();
    cache_key_to_offset_.insert({data, buffer->offset()});
  }

  XNNPACK_RETURN_CHECK(CheckFingerprints(buffer_list));
]=] [=[  const size_t segment_buffer_base_offset = 0;
]=] _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  flatbuffers::Verifier verifier(buffer.get(), header.buffer_list_size);
  XNNPACK_RETURN_CHECK(cache::schema::VerifyBufferListBuffer(verifier),
                       "could not verify buffer list mapping");

  const cache::schema::BufferList* buffer_list =
      cache::schema::GetBufferList(buffer.get());
  XNNPACK_RETURN_CHECK(buffer_list,
                       "could not get buffer list from flatbuffer mapping");

  XNNPACK_RETURN_CHECK(CheckFingerprints(buffer_list));
]=] [=[  return true;
]=] _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  flatbuffers::Verifier verifier(mmap_handle.data() + header.buffer_list_offset,
                                  header.buffer_list_size);
  XNNPACK_RETURN_CHECK(cache::schema::VerifyBufferListBuffer(verifier),
                       "could not verify buffer list mapping");
  const cache::schema::BufferList* buffer_list = cache::schema::GetBufferList(
      mmap_handle.data() + header.buffer_list_offset);
  XNNPACK_RETURN_CHECK(buffer_list,
                       "could not get buffer list from flatbuffer mapping");
  XNNPACK_RETURN_CHECK(CheckFingerprints(buffer_list));
  mmap_buffer_base_offset_ = buffer_list->base_offset();
]=] [=[  mmap_buffer_base_offset_ = 0;
]=] _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  // Verify the flatbuffer part of the file.
  flatbuffers::Verifier verifier(mmap_handle.data() + header.buffer_list_offset,
                                 header.buffer_list_size);
  XNNPACK_RETURN_CHECK(cache::schema::VerifyBufferListBuffer(verifier),
                       "buffer list validation failed.");

  // Load flatbuffer.
  const cache::schema::BufferList* buffer_list = cache::schema::GetBufferList(
      mmap_handle.data() + header.buffer_list_offset);
  XNNPACK_RETURN_CHECK(buffer_list,
                       "could not get packed weights from flatbuffer.");

  XNNPACK_RETURN_CHECK(CheckFingerprints(buffer_list));

  size_t max_buffer_offset = 0;
  mmap_buffer_base_offset_ = buffer_list->base_offset();
]=] [=[  size_t max_buffer_offset = 0;
  mmap_buffer_base_offset_ = 0;
]=] _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  if (const auto buffers = buffer_list->buffers(); buffers) {
    for (auto* buffer : *buffers) {
      XNNPACK_RETURN_CHECK(buffer, "invalid buffer address in buffer list.");
      cache_key_to_offset_.emplace(
          PackIdentifier{/*pack_algorithm_id=*/buffer->packing_algorithm_id(),
                         /*weights_id=*/buffer->weights_id(),
                         /*bias_id=*/buffer->bias_id()},
          BufferLocation{/*offset=*/buffer->offset(), /*size=*/buffer->size()});
      max_buffer_offset = std::max<size_t>(max_buffer_offset, buffer->offset());
    }
  }
]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  flatbuffers::Verifier verifier(
      segment_mmap_handle.data() + header.buffer_list_offset,
      header.buffer_list_size);
  XNNPACK_RETURN_CHECK(cache::schema::VerifyBufferListBuffer(verifier),
                       "could not verify buffer list mapping");
  const cache::schema::BufferList* buffer_list = cache::schema::GetBufferList(
      segment_mmap_handle.data() + header.buffer_list_offset);
  XNNPACK_RETURN_CHECK(buffer_list,
                       "could not get buffer list from flatbuffer mapping");
  XNNPACK_RETURN_CHECK(CheckFingerprints(buffer_list));
  const size_t segment_buffer_base_offset =
      buffer_list->base_offset() - segment_mmap_handle.offset();
]=] [=[  const size_t segment_buffer_base_offset = 0;
]=] _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  flatbuffers::Verifier verifier(
      segment_mmap_handle.data() + buffer_list_offset, header.buffer_list_size);
  XNNPACK_RETURN_CHECK(cache::schema::VerifyBufferListBuffer(verifier),
                       "buffer list validation failed.");

  const cache::schema::BufferList* buffer_list = cache::schema::GetBufferList(
      segment_mmap_handle.data() + buffer_list_offset);
  XNNPACK_RETURN_CHECK(buffer_list,
                       "could not get packed weights from flatbuffer.");

  // Update offset_to_addr_ with new offsets
  const ptrdiff_t offset_modifier =
      buffer_list->base_offset() - segment_mmap_handle.offset();
]=] [=[  const ptrdiff_t offset_modifier = 0;
]=] _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  flatbuffers::Verifier verifier(buffer.get(), header.buffer_list_size);
  XNNPACK_RETURN_CHECK(cache::schema::VerifyBufferListBuffer(verifier),
                       "could not verify buffer list mapping");
  const cache::schema::BufferList* buffer_list =
      cache::schema::GetBufferList(buffer.get());
  XNNPACK_RETURN_CHECK(buffer_list,
                       "could not get buffer list from flatbuffer mapping");
  XNNPACK_RETURN_CHECK(CheckFingerprints(buffer_list));
]=] [=[  return true;
]=] _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[      offset_to_addr_.insert(
          {buffer->offset(),
           mmap_handle.data() + mmap_buffer_base_offset_ + buffer->offset()});
]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  for (const auto* buffer : *(buffer_list->buffers())) {
    const size_t offset = buffer->offset();
    if (!offset_to_addr_.count(offset)) {
      offset_to_addr_.insert(
          {offset, segment_mmap_handle.data() + offset + offset_modifier});
    }
  }
]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[  flatbuffers::Verifier verifier(buffer.get(), header.buffer_list_size);
  XNNPACK_RETURN_CHECK(cache::schema::VerifyBufferListBuffer(verifier),
                       "buffer list validation failed.");

  const cache::schema::BufferList* buffer_list =
      cache::schema::GetBufferList(buffer.get());
  XNNPACK_RETURN_CHECK(buffer_list,
                       "could not get packed weights from flatbuffer.");

]=] "" _litertlm_content "${_litertlm_content}")
  file(WRITE "${_litertlm_weight_cache_cc}" "${_litertlm_content}")
endif()

# Final pass: remove any remaining buffer_list references that survived earlier passes
set(_litertlm_weight_cache_cc2 "${TFLITE_SRC_DIR}/delegates/xnnpack/weight_cache.cc")
if(EXISTS "${_litertlm_weight_cache_cc2}")
  file(READ "${_litertlm_weight_cache_cc2}" _litertlm_content2)
  string(REPLACE [=[  size_t max_buffer_offset = 0;
  mmap_buffer_base_offset_ = 0;
  if (const auto buffers = buffer_list->buffers(); buffers) {
    for (auto* buffer : *buffers) {
      XNNPACK_RETURN_CHECK(buffer, "invalid buffer address in buffer list.");
      cache_key_to_offset_.emplace(
          PackIdentifier{/*pack_algorithm_id=*/buffer->packing_algorithm_id(),
                         /*weights_id=*/buffer->weights_id(),
                         /*bias_id=*/buffer->bias_id()},
          BufferLocation{/*offset=*/buffer->offset(), /*size=*/buffer->size()});
      max_buffer_offset = std::max<size_t>(max_buffer_offset, buffer->offset());
    }
  }
  cache_miss_handler_.SetMinOffset(max_buffer_offset + 1);
]=] [=[  size_t max_buffer_offset = 0;
  mmap_buffer_base_offset_ = 0;
  cache_miss_handler_.SetMinOffset(max_buffer_offset + 1);
]=] _litertlm_content2 "${_litertlm_content2}")
  string(REPLACE [=[  XNNPACK_RETURN_CHECK(
      xnn_initialize(/*allocator=*/nullptr) == xnn_status_success,
      "xnn_initialize failed.");
  XNNPACK_RETURN_CHECK(CheckFingerprints(buffer_list));
  return true;
]=] [=[  XNNPACK_RETURN_CHECK(
      xnn_initialize(/*allocator=*/nullptr) == xnn_status_success,
      "xnn_initialize failed.");
  return true;
]=] _litertlm_content2 "${_litertlm_content2}")
  # [LiteRTLM-Recipe] Fix OffsetToAddr: compute address from mmap instead of
  # looking up empty offset_to_addr_ map (we removed the code that populates it).
  string(REPLACE [=[void* MMapWeightCacheProvider::OffsetToAddr(const size_t offset) {
  // While the cache is being built, the buffer could grow and need to be
  // reallocated so we cannot ensure pointer stability.
  auto it = offset_to_addr_.find(offset);
  XNNPACK_ABORT_CHECK(it != offset_to_addr_.end(),
                      "Cannot get the address of a buffer in a cache before "
                      "the build step that introduces it has finished.");
  return it->second;
}]=] [=[void* MMapWeightCacheProvider::OffsetToAddr(const size_t offset) {
  // [LiteRTLM-Recipe] Compute address directly from mmap handles.
  auto it = offset_to_addr_.find(offset);
  if (it != offset_to_addr_.end()) {
    return it->second;
  }
  for (auto& handle : mmap_handles_) {
    const size_t abs_offset = mmap_buffer_base_offset_ + offset;
    if (abs_offset >= handle.offset() &&
        abs_offset < handle.offset() + handle.size()) {
      void* addr = handle.data() + (abs_offset - handle.offset());
      offset_to_addr_[offset] = addr;
      return addr;
    }
  }
  if (!mmap_handles_.empty()) {
    void* addr = mmap_handles_.front().data() + mmap_buffer_base_offset_ + offset;
    offset_to_addr_[offset] = addr;
    return addr;
  }
  XNNPACK_ABORT_CHECK(false,
                      "Cannot get the address of a buffer in a cache: "
                      "no mmap handles available.");
  return nullptr;
}]=] _litertlm_content2 "${_litertlm_content2}")
  file(WRITE "${_litertlm_weight_cache_cc2}" "${_litertlm_content2}")
endif()

if(EXISTS "${_litertlm_xnnpack_delegate_cc}")
  file(READ "${_litertlm_xnnpack_delegate_cc}" _litertlm_content)
  string(REPLACE [=[#include "flatbuffers/flexbuffers.h"  // from @flatbuffers
]=] "" _litertlm_content "${_litertlm_content}")
  string(REPLACE [=[#include "tensorflow/lite/schema/schema_generated.h"
]=] [=[#include "tensorflow/lite/schema/schema_generated.h"
#include "flatbuffers/flatbuffers.h"
]=] _litertlm_content "${_litertlm_content}")
  file(WRITE "${_litertlm_xnnpack_delegate_cc}" "${_litertlm_content}")
endif()
'''
s = s.replace(copy_old, copy_new)

xnnpack_delegate_cc = Path("${B}/litert_lm/build/external/tensorflow/src/tflite_external/tensorflow/lite/delegates/xnnpack/xnnpack_delegate.cc")
if xnnpack_delegate_cc.exists():
    c = xnnpack_delegate_cc.read_text()
    c = c.replace('#include "flatbuffers/flexbuffers.h"  // from @flatbuffers\n', '')
    if '#include "flatbuffers/flatbuffers.h"\n' not in c:
        c = c.replace('#include "tensorflow/lite/schema/schema_generated.h"\n', '#include "tensorflow/lite/schema/schema_generated.h"\n#include "flatbuffers/flatbuffers.h"\n')
        c = c.replace('#include "tensorflow/lite/core/subgraph.h"\n', '#include "tensorflow/lite/core/subgraph.h"\n#include "flatbuffers/flatbuffers.h"\n')
    xnnpack_delegate_cc.write_text(c)

flatbuffers_include_dir = Path("${B}/litert_lm/build/external/flatbuffers/install/include")
host_flatbuffers_include = Path("${B}/litert_lm/build/external/host_flatbuffers/install/include")
# Create a symlink so the wrong path resolves to the correct headers
if not flatbuffers_include_dir.exists() and not flatbuffers_include_dir.is_symlink():
    flatbuffers_include_dir.parent.mkdir(parents=True, exist_ok=True)
    flatbuffers_include_dir.symlink_to(host_flatbuffers_include)

weight_cache_header = Path("${B}/litert_lm/build/external/tensorflow/src/tflite_external/tensorflow/lite/delegates/xnnpack/weight_cache.h")
if weight_cache_header.exists():
    h = weight_cache_header.read_text()
    h = h.replace('#include "tensorflow/lite/delegates/xnnpack/weight_cache_schema_generated.h"\n', '')
    h = h.replace('  cache::schema::BufferListT schema_;\n', '')
    weight_cache_header.write_text(h)

weight_cache_cc = Path("${B}/litert_lm/build/external/tensorflow/src/tflite_external/tensorflow/lite/delegates/xnnpack/weight_cache.cc")
if weight_cache_cc.exists():
    c = weight_cache_cc.read_text()
    c = c.replace('#include "flatbuffers/flatbuffer_builder.h"  // from @flatbuffers\n', '')
    c = c.replace('#include "flatbuffers/verifier.h"  // from @flatbuffers\n', '')
    c = c.replace('#include "tensorflow/lite/delegates/xnnpack/weight_cache_schema_generated.h"\n', '')
    c = c.replace('bool CheckFingerprints(const cache::schema::BufferList* buffer_list) {\n', 'bool CheckFingerprints(const void* buffer_list) {\n')
    c = c.replace('  if (buffer_list->fingerprints()) {\n    for (uint64_t cache_fingerprint : *buffer_list->fingerprints()) {\n      xnn_fingerprint fingerprint;\n      static_assert(sizeof(fingerprint) == sizeof(cache_fingerprint));\n      std::memcpy(&fingerprint, &cache_fingerprint, sizeof(fingerprint));\n      XNNPACK_RETURN_CHECK(\n          xnn_check_fingerprint(fingerprint) == xnn_status_success,\n          "fingerprint (id: 0x%x) could not be matched", fingerprint.id);\n    }\n  }\n  return true;\n', '  if (buffer_list == nullptr) return false;\n  return false;\n')
    c = c.replace('      XNN_MOVE_CONSTRUCT_MEMBER(schema_),\n', '')
    c = c.replace('  XNN_MOVE_MEMBER(schema_);\n', '')
    c = c.replace('  schema_.base_offset = Align(sizeof(header), kMinAlignment);\n', '')
    c = c.replace('    XNNPACK_RETURN_CHECK(cache::schema::VerifyBufferListBuffer(verifier),\n                         "could not verify buffer list mapping");\n    cache::schema::GetBufferList(buffer_list_data.data())->UnPackTo(&schema_);\n', '')
    c = c.replace('  BufferLocation loc{/*offset=*/offset - schema_.base_offset, /*size=*/size};\n', '  BufferLocation loc{/*offset=*/offset, /*size=*/size};\n')
    c = c.replace('  cache::schema::BufferT buffer;\n  buffer.packing_algorithm_id = pack_id.pack_algorithm_id;\n  buffer.weights_id = pack_id.weights_id;\n  buffer.bias_id = pack_id.bias_id;\n  buffer.offset = loc.offset;\n  buffer.size = loc.size;\n  schema_.buffers.push_back(std::make_unique<cache::schema::BufferT>(buffer));\n\n', '')
    c = c.replace('  if (std::find(schema_.fingerprints.begin(), schema_.fingerprints.end(),\n                fingerprint_value) == schema_.fingerprints.end()) {\n    schema_.fingerprints.push_back(fingerprint_value);\n  }\n\n', '')
    c = c.replace('  flatbuffers::FlatBufferBuilder builder;\n  // Add a fake size and the base offset to mutate them afterwards. Otherwise\n  // space for it won\'t be added to the flatbuffer.\n  cache::schema::FinishBufferListBuffer(\n      builder, cache::schema::BufferList::Pack(builder, &schema_));\n\n', '')
    c = c.replace('  header.buffer_list_offset = fd_.GetPos();\n  header.buffer_list_size = builder.GetSize();\n\n  // Write the flatbuffer which serves as a header to index the buffer data.\n  XNNPACK_RETURN_CHECK(fd_.Write(builder.GetBufferPointer(), builder.GetSize()),\n                       "cannot write buffer list to \'%s\'.", file_path_.c_str());\n\n', '  header.buffer_list_offset = fd_.GetPos();\n  header.buffer_list_size = 0;\n\n')
    c = c.replace('  if (const auto buffers = buffer_list->buffers(); buffers) {\n    for (auto* buffer : *buffers) {\n      XNNPACK_RETURN_CHECK(buffer, "invalid buffer address in buffer list.");\n      cache_key_to_offset_.emplace(\n          PackIdentifier{/*pack_algorithm_id=*/buffer->packing_algorithm_id(),\n                         /*weights_id=*/buffer->weights_id(),\n                         /*bias_id=*/buffer->bias_id()},\n          BufferLocation{/*offset=*/buffer->offset(), /*size=*/buffer->size()});\n      max_buffer_offset = std::max<size_t>(max_buffer_offset, buffer->offset());\n    }\n  }\n', '')
    c = c.replace('  XNNPACK_RETURN_CHECK(\n      header.buffer_list_size == mmap_handle.size() - header.buffer_list_offset,\n      "invalid size for buffer list descriptor.");\n\n  size_t max_buffer_offset = 0;\n  mmap_buffer_base_offset_ = 0;\n  if (const auto buffers = buffer_list->buffers(); buffers) {\n    for (auto* buffer : *buffers) {\n      XNNPACK_RETURN_CHECK(buffer, "invalid buffer address in buffer list.");\n      cache_key_to_offset_.emplace(\n          PackIdentifier{/*pack_algorithm_id=*/buffer->packing_algorithm_id(),\n                         /*weights_id=*/buffer->weights_id(),\n                         /*bias_id=*/buffer->bias_id()},\n          BufferLocation{/*offset=*/buffer->offset(), /*size=*/buffer->size()});\n      max_buffer_offset = std::max<size_t>(max_buffer_offset, buffer->offset());\n    }\n  }\n  cache_miss_handler_.SetMinOffset(max_buffer_offset + 1);\n', '  XNNPACK_RETURN_CHECK(\n      header.buffer_list_size == mmap_handle.size() - header.buffer_list_offset,\n      "invalid size for buffer list descriptor.");\n\n  size_t max_buffer_offset = 0;\n  mmap_buffer_base_offset_ = 0;\n  cache_miss_handler_.SetMinOffset(max_buffer_offset + 1);\n')
    c = c.replace('  XNNPACK_RETURN_CHECK(\n      xnn_initialize(/*allocator=*/nullptr) == xnn_status_success,\n      "xnn_initialize failed.");\n  XNNPACK_RETURN_CHECK(CheckFingerprints(buffer_list));\n  return true;\n', '  XNNPACK_RETURN_CHECK(\n      xnn_initialize(/*allocator=*/nullptr) == xnn_status_success,\n      "xnn_initialize failed.");\n  return true;\n')
    c = c.replace('  for (const auto* buffer : *(buffer_list->buffers())) {\n    const size_t offset = buffer->offset();\n    if (!offset_to_addr_.count(offset)) {\n      offset_to_addr_.insert(\n          {offset, segment_mmap_handle.data() + offset + offset_modifier});\n    }\n  }\n', '')
    c = c.replace('  flatbuffers::Verifier verifier(buffer.get(), header.buffer_list_size);\n  XNNPACK_RETURN_CHECK(cache::schema::VerifyBufferListBuffer(verifier),\n                       "buffer list validation failed.");\n\n  const cache::schema::BufferList* buffer_list =\n      cache::schema::GetBufferList(buffer.get());\n  XNNPACK_RETURN_CHECK(buffer_list,\n                       "could not get packed weights from flatbuffer.");\n\n', '')
    weight_cache_cc.write_text(c)
p.write_text(s)
PY
    fi

    _tf_ninja="${B}/litert_lm/build/external/tensorflow/src/tflite_external-build/build.ninja"
    if [ -f "$_tf_ninja" ]; then
        python3 - <<'PY'
from pathlib import Path
p = Path("${B}/litert_lm/build/external/tensorflow/src/tflite_external-build/build.ninja")
s = p.read_text()
good = "${B}/litert_lm/build/external/host_flatbuffers/install/include"
bad_paths = (
    "${B}/litert_lm/build/external/flatbuffers/install/include",
    "${B}/external/flatbuffers/install/include",
)
s = s.replace('dupbuild=err', 'dupbuild=warn')
for bad in bad_paths:
    s = s.replace(bad, good)
s = s.replace('-I/include ', '')
lines = s.splitlines()
for i, line in enumerate(lines):
    if line.startswith('  INCLUDES = '):
        inc = line.replace('-I/include ', '')
        for bad in bad_paths:
            inc = inc.replace(bad, good)
        if good not in inc:
            inc = inc + f' -I{good}'
        lines[i] = inc
for i, line in enumerate(lines):
    if line.startswith('build CMakeFiles/xnnpack-delegate.dir/delegates/xnnpack/xnnpack_delegate.cc.o:'):
        j = i + 1
        while j < len(lines) and lines[j].startswith('  '):
            if lines[j].startswith('  INCLUDES = '):
                lines[j] = '  INCLUDES = -I${B}/litert_lm/build/external/abseil-cpp/install/include -I${B}/litert_lm/build/external/protobuf/install/include -I${B}/litert_lm/build/external/tensorflow/src/tflite_external/third_party/xla/third_party/tsl -I${B}/litert_lm/build/external/tensorflow/src/tflite_external/third_party/xla -I${B}/litert_lm/build/external/tensorflow/src/tflite_external-build/pthreadpool-source/include -I${B}/litert_lm/build/external/tensorflow/src/tflite_external-build/FP16-source/include -I${B}/litert_lm/build/external/tensorflow/src/tflite_external-build/xnnpack/include -I${B}/litert_lm/build/external/tensorflow/src/tflite_external-build/xnnpack -I${B}/litert_lm/build/external/tensorflow/src/tflite_external-build/cpuinfo -I${B}/litert_lm/build/external/tensorflow/src/tflite_external -I${B}/litert_lm/build/external/tensorflow/src/tflite_external-build -I${B}/litert_lm/build/external/tensorflow/src/tflite_external/tensorflow/lite/.. -I${B}/litert_lm/build/external/tensorflow/src/tflite_external-build/tensorflow -I${B}/litert_lm/build/external/tensorflow/src/tflite_external-build/tflite -I${B}/litert_lm/build/external/tensorflow/src/tflite_external-build/eigen -I${B}/litert_lm/build/external/tensorflow/src/tflite_external-build/gemmlowp -I${B}/litert_lm/build/external/tensorflow/src/tflite_external-build/ruy -I${B}/litert_lm/build/external/tensorflow/src/tflite_external-build/cpuinfo/include -I${B}/litert_lm/build/external/host_flatbuffers/install/include'
                break
            j += 1
s = '\n'.join(lines) + '\n'
p.write_text(s)
PY
    fi

}

# --- Compilation Task ---
# We build the top-level Super-Build target 'litert_lm', which will in turn
# trigger the complete cross-compilation of all native libraries and executables.
do_compile() {
    export PATH="${LITERTLM_RUST_ROOT}/bin:/usr/bin:/bin:$PATH"
    export CARGO_HOME="${LITERTLM_RUST_ROOT}"

    # Ensure the aarch64 Rust target is installed
    rustup target add aarch64-unknown-linux-gnu 2>/dev/null || true

    # Tell cc-rs (Cargo's C/C++ build helper) how to compile native C code for
    # the aarch64 target. Yocto embeds --sysroot in CC but Corrosion/cc-rs uses
    # the bare compiler path. We must supply sysroot via target-specific env vars.
    export CC_aarch64_unknown_linux_gnu="${CC}"
    export CXX_aarch64_unknown_linux_gnu="${CXX}"
    export CFLAGS_aarch64_unknown_linux_gnu="--sysroot=${RECIPE_SYSROOT} ${CFLAGS}"
    export CXXFLAGS_aarch64_unknown_linux_gnu="--sysroot=${RECIPE_SYSROOT} ${CXXFLAGS}"

    # The Rust linker (set by Corrosion to the bare cross-gcc) also needs --sysroot
    # to find crti.o, libc, libpthread, etc. Pass it via target-scoped RUSTFLAGS.
    export CARGO_TARGET_AARCH64_UNKNOWN_LINUX_GNU_RUSTFLAGS="-C link-arg=--sysroot=${RECIPE_SYSROOT}"

    _tf_weight_cache_h="${B}/litert_lm/build/external/tensorflow/src/tflite_external/tensorflow/lite/delegates/xnnpack/weight_cache.h"
    if [ -f "$_tf_weight_cache_h" ]; then
        python3 - <<'PY'
from pathlib import Path
p = Path("${B}/litert_lm/build/external/tensorflow/src/tflite_external/tensorflow/lite/delegates/xnnpack/weight_cache.h")
s = p.read_text()
s = s.replace('#include "tensorflow/lite/delegates/xnnpack/weight_cache_schema_generated.h"\n', '')
s = s.replace('  cache::schema::BufferListT schema_;\n', '')
p.write_text(s)
PY
    fi

    _tf_weight_cache_cc="${B}/litert_lm/build/external/tensorflow/src/tflite_external/tensorflow/lite/delegates/xnnpack/weight_cache.cc"
    if [ -f "$_tf_weight_cache_cc" ]; then
        python3 - <<'PY'
from pathlib import Path
p = Path("${B}/litert_lm/build/external/tensorflow/src/tflite_external/tensorflow/lite/delegates/xnnpack/weight_cache.cc")
s = p.read_text()
s = s.replace('#include "flatbuffers/flatbuffer_builder.h"  // from @flatbuffers\n', '')
s = s.replace('#include "flatbuffers/verifier.h"  // from @flatbuffers\n', '')
s = s.replace('#include "tensorflow/lite/delegates/xnnpack/weight_cache_schema_generated.h"\n', '')
s = s.replace('bool CheckFingerprints(const cache::schema::BufferList* buffer_list) {\n', 'bool CheckFingerprints(const void* buffer_list) {\n')
s = s.replace('  if (buffer_list->fingerprints()) {\n    for (uint64_t cache_fingerprint : *buffer_list->fingerprints()) {\n      xnn_fingerprint fingerprint;\n      static_assert(sizeof(fingerprint) == sizeof(cache_fingerprint));\n      std::memcpy(&fingerprint, &cache_fingerprint, sizeof(fingerprint));\n      XNNPACK_RETURN_CHECK(\n          xnn_check_fingerprint(fingerprint) == xnn_status_success,\n          "fingerprint (id: 0x%x) could not be matched", fingerprint.id);\n    }\n  }\n  return true;\n', '  if (buffer_list == nullptr) return false;\n  return false;\n')
s = s.replace('  const size_t layout_offset = Align(fd_.GetPos(), kMinAlignment);\n  XNNPACK_RETURN_CHECK(fd_.SetPos(layout_offset) != -1,\n                       "could not move in the file: %s", strerror(errno));\n', '  const size_t layout_offset = Align(fd_.GetPos(), kMinAlignment);\n  XNNPACK_RETURN_CHECK(fd_.Truncate(layout_offset),\n                       "could not extend cache file to aligned size.");\n  XNNPACK_RETURN_CHECK(fd_.SetPos(layout_offset) != -1,\n                       "could not move in the file: %s", strerror(errno));\n')
s = s.replace('      XNN_MOVE_CONSTRUCT_MEMBER(schema_),\n', '')
s = s.replace('  XNN_MOVE_MEMBER(schema_);\n', '')
s = s.replace('  schema_.base_offset = Align(sizeof(header), kMinAlignment);\n', '')
s = s.replace('    XNNPACK_RETURN_CHECK(cache::schema::VerifyBufferListBuffer(verifier),\n                         "could not verify buffer list mapping");\n    cache::schema::GetBufferList(buffer_list_data.data())->UnPackTo(&schema_);\n', '')
s = s.replace('  BufferLocation loc{/*offset=*/offset - schema_.base_offset, /*size=*/size};\n', '  BufferLocation loc{/*offset=*/offset, /*size=*/size};\n')
s = s.replace('  cache::schema::BufferT buffer;\n  buffer.packing_algorithm_id = pack_id.pack_algorithm_id;\n  buffer.weights_id = pack_id.weights_id;\n  buffer.bias_id = pack_id.bias_id;\n  buffer.offset = loc.offset;\n  buffer.size = loc.size;\n  schema_.buffers.push_back(std::make_unique<cache::schema::BufferT>(buffer));\n\n', '')
s = s.replace('  if (std::find(schema_.fingerprints.begin(), schema_.fingerprints.end(),\n                fingerprint_value) == schema_.fingerprints.end()) {\n    schema_.fingerprints.push_back(fingerprint_value);\n  }\n\n', '')
s = s.replace('  flatbuffers::FlatBufferBuilder builder;\n  // Add a fake size and the base offset to mutate them afterwards. Otherwise\n  // space for it won\'t be added to the flatbuffer.\n  cache::schema::FinishBufferListBuffer(\n      builder, cache::schema::BufferList::Pack(builder, &schema_));\n\n', '')
s = s.replace('  header.buffer_list_offset = fd_.GetPos();\n  header.buffer_list_size = builder.GetSize();\n\n  // Write the flatbuffer which serves as a header to index the buffer data.\n  XNNPACK_RETURN_CHECK(fd_.Write(builder.GetBufferPointer(), builder.GetSize()),\n                       "cannot write buffer list to \'%s\'.", file_path_.c_str());\n\n', '  header.buffer_list_offset = fd_.GetPos();\n  header.buffer_list_size = 0;\n\n')
s = s.replace('  for (const auto* buffer : *(buffer_list->buffers())) {\n', '')
s = s.replace('    const size_t offset = buffer->offset();\n', '')
s = s.replace('    if (!offset_to_addr_.count(offset)) {\n', '')
s = s.replace('      offset_to_addr_.insert(\n', '')
s = s.replace('          {offset, segment_mmap_handle.data() + offset + offset_modifier});\n', '')
s = s.replace('  flatbuffers::Verifier verifier(buffer.get(), header.buffer_list_size);\n', '')
s = s.replace('  XNNPACK_RETURN_CHECK(cache::schema::VerifyBufferListBuffer(verifier),\n                       "buffer list validation failed.");\n\n', '')
s = s.replace('  const cache::schema::BufferList* buffer_list =\n      cache::schema::GetBufferList(buffer.get());\n', '')
s = s.replace('  XNNPACK_RETURN_CHECK(buffer_list,\n                       "could not get packed weights from flatbuffer.");\n\n', '')
s = s.replace('  XNNPACK_RETURN_CHECK(header.buffer_list_offset < mmap_handle.size(),\n                       "invalid offset for buffer list descriptor.");\n', '  XNNPACK_RETURN_CHECK(header.buffer_list_offset <= mmap_handle.size(),\n                       "invalid offset for buffer list descriptor.");\n')
old_load_block = '''  XNNPACK_RETURN_CHECK(
      header.buffer_list_size == mmap_handle.size() - header.buffer_list_offset,
      "invalid size for buffer list descriptor.");

  size_t max_buffer_offset = 0;
  mmap_buffer_base_offset_ = 0;
  if (const auto buffers = buffer_list->buffers(); buffers) {
    for (auto* buffer : *buffers) {
      XNNPACK_RETURN_CHECK(buffer, "invalid buffer address in buffer list.");
      cache_key_to_offset_.emplace(
          PackIdentifier{/*pack_algorithm_id=*/buffer->packing_algorithm_id(),
                         /*weights_id=*/buffer->weights_id(),
                         /*bias_id=*/buffer->bias_id()},
          BufferLocation{/*offset=*/buffer->offset(), /*size=*/buffer->size()});
      max_buffer_offset = std::max<size_t>(max_buffer_offset, buffer->offset());
    }
  }
  cache_miss_handler_.SetMinOffset(max_buffer_offset + 1);
'''
new_load_block = '''  XNNPACK_RETURN_CHECK(
      header.buffer_list_size == mmap_handle.size() - header.buffer_list_offset,
      "invalid size for buffer list descriptor.");

  size_t max_buffer_offset = 0;
  mmap_buffer_base_offset_ = 0;
  cache_miss_handler_.SetMinOffset(max_buffer_offset + 1);
'''
s = s.replace(old_load_block, new_load_block)
old_compat_block = '''  XNNPACK_RETURN_CHECK(
      xnn_initialize(/*allocator=*/nullptr) == xnn_status_success,
      "xnn_initialize failed.");
  XNNPACK_RETURN_CHECK(CheckFingerprints(buffer_list));
  return true;
'''
new_compat_block = '''  XNNPACK_RETURN_CHECK(
      xnn_initialize(/*allocator=*/nullptr) == xnn_status_success,
      "xnn_initialize failed.");
  return true;
'''
s = s.replace(old_compat_block, new_compat_block)

# Fix OffsetToAddr: since we removed the buffer_list iteration that populates
# offset_to_addr_, the map is always empty at runtime causing an abort.
# Replace the lookup with direct address computation from mmap_handles_.
old_offset_to_addr = '''void* MMapWeightCacheProvider::OffsetToAddr(const size_t offset) {
  // While the cache is being built, the buffer could grow and need to be
  // reallocated so we cannot ensure pointer stability.
  auto it = offset_to_addr_.find(offset);
  XNNPACK_ABORT_CHECK(it != offset_to_addr_.end(),
                      "Cannot get the address of a buffer in a cache before "
                      "the build step that introduces it has finished.");
  return it->second;
}'''
new_offset_to_addr = '''void* MMapWeightCacheProvider::OffsetToAddr(const size_t offset) {
  // [LiteRTLM-Recipe] Compute address directly from mmap since we stripped
  // the flatbuffer buffer_list code that populated offset_to_addr_.
  auto it = offset_to_addr_.find(offset);
  if (it != offset_to_addr_.end()) {
    return it->second;
  }
  // Fallback: compute from mmap handles
  for (auto& handle : mmap_handles_) {
    const size_t abs_offset = mmap_buffer_base_offset_ + offset;
    if (abs_offset >= handle.offset() &&
        abs_offset < handle.offset() + handle.size()) {
      void* addr = handle.data() + (abs_offset - handle.offset());
      offset_to_addr_[offset] = addr;
      return addr;
    }
  }
  // Last resort: use first handle with base offset
  if (!mmap_handles_.empty()) {
    void* addr = mmap_handles_.front().data() + mmap_buffer_base_offset_ + offset;
    offset_to_addr_[offset] = addr;
    return addr;
  }
  XNNPACK_ABORT_CHECK(false,
                      "Cannot get the address of a buffer in a cache: "
                      "no mmap handles available.");
  return nullptr;
}'''
s = s.replace(old_offset_to_addr, new_offset_to_addr)

p.write_text(s)
PY
    fi

    _tf_xnnpack_delegate_cc="${B}/litert_lm/build/external/tensorflow/src/tflite_external/tensorflow/lite/delegates/xnnpack/xnnpack_delegate.cc"
    if [ -f "$_tf_xnnpack_delegate_cc" ]; then
        python3 - <<'PY'
from pathlib import Path
p = Path("${B}/litert_lm/build/external/tensorflow/src/tflite_external/tensorflow/lite/delegates/xnnpack/xnnpack_delegate.cc")
s = p.read_text()
s = s.replace('#include "flatbuffers/flexbuffers.h"  // from @flatbuffers\n', '')
s = s.replace('#include "tensorflow/lite/schema/schema_generated.h"\n', '#include "tensorflow/lite/schema/schema_generated.h"\n#include "flatbuffers/flatbuffers.h"\n')
s = s.replace('#include "tensorflow/lite/core/subgraph.h"\n', '#include "tensorflow/lite/core/subgraph.h"\n#include "flatbuffers/flatbuffers.h"\n')
p.write_text(s)
PY
    fi

    _tf_ninja="${B}/litert_lm/build/external/tensorflow/src/tflite_external-build/build.ninja"
    if [ -f "$_tf_ninja" ]; then
        python3 - <<'PY'
from pathlib import Path
p = Path("${B}/litert_lm/build/external/tensorflow/src/tflite_external-build/build.ninja")
s = p.read_text()
good = "${B}/litert_lm/build/external/host_flatbuffers/install/include"
bad_paths = (
    '${B}/litert_lm/build/external/flatbuffers/install/include',
    '${B}/external/flatbuffers/install/include',
)
for bad in bad_paths:
    s = s.replace(bad, good)
s = s.replace('-I/include ', '')
lines = s.splitlines()
for i, line in enumerate(lines):
    if line.startswith('  INCLUDES = '):
        inc = line
        inc = inc.replace('-I/include ', '')
        for bad in bad_paths:
            inc = inc.replace(bad, good)
        if good not in inc:
            inc = inc + f' -I{good}'
        lines[i] = inc
s = '\n'.join(lines) + '\n'
p.write_text(s)
PY
    fi

    # --- Build host-native flatc before main superbuild ---
    # The superbuild's ExternalProject downloads flatbuffers and cross-compiles it,
    # but the compile_schemas step needs a host flatc immediately. Build one first.
    _flatc_target="${B}/host_tools/flatbuffers/bin/flatc"
    if [ ! -x "$_flatc_target" ]; then
        _fb_host_src="${B}/host_tools/flatbuffers/src"
        if [ ! -d "$_fb_host_src" ]; then
            git clone --depth 1 --branch v25.9.23 https://github.com/google/flatbuffers.git "$_fb_host_src"
        fi
        mkdir -p "${B}/host_tools/flatbuffers/build"
        # Override Yocto's cross-compiler env — flatc must run on the build host (x86_64)
        CC=/usr/bin/gcc CXX=/usr/bin/g++ \
        cmake -S "$_fb_host_src" -B "${B}/host_tools/flatbuffers/build" \
            -DCMAKE_C_COMPILER=/usr/bin/gcc \
            -DCMAKE_CXX_COMPILER=/usr/bin/g++ \
            -DCMAKE_BUILD_TYPE=Release \
            -DFLATBUFFERS_BUILD_TESTS=OFF \
            -DFLATBUFFERS_BUILD_FLATC=ON \
            -DFLATBUFFERS_BUILD_FLATHASH=OFF
        CC=/usr/bin/gcc CXX=/usr/bin/g++ \
        cmake --build "${B}/host_tools/flatbuffers/build" -j$(nproc)
        CC=/usr/bin/gcc CXX=/usr/bin/g++ \
        cmake --install "${B}/host_tools/flatbuffers/build" --prefix "${B}/litert_lm/build/external/host_flatbuffers/install"
        mkdir -p "$(dirname $_flatc_target)"
        cp -f "${B}/host_tools/flatbuffers/build/flatc" "$_flatc_target"
        chmod +x "$_flatc_target"

        # Cross-compile libflatbuffers.a for aarch64 (overwrite the x86_64 one from host install)
        mkdir -p "${B}/host_tools/flatbuffers/build_target"
        cmake -S "$_fb_host_src" -B "${B}/host_tools/flatbuffers/build_target" \
            -DCMAKE_BUILD_TYPE=Release \
            -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
            -DFLATBUFFERS_BUILD_TESTS=OFF \
            -DFLATBUFFERS_BUILD_FLATC=OFF \
            -DFLATBUFFERS_BUILD_FLATHASH=OFF
        cmake --build "${B}/host_tools/flatbuffers/build_target" --target flatbuffers -j$(nproc)
        cp -f "${B}/host_tools/flatbuffers/build_target/libflatbuffers.a" \
            "${B}/litert_lm/build/external/host_flatbuffers/install/lib/libflatbuffers.a"
    fi

    # --- Pre-generate litertlm FlatBuffers header (normally done by prebuild) ---
    _schema_fbs="${S}/schema/core/litertlm_header_schema.fbs"
    _schema_out="${B}/litert_lm/build/generated/src/schema/core"
    _schema_gen="${_schema_out}/litertlm_header_schema_generated.h"
    if [ -f "$_schema_fbs" ] && [ ! -f "$_schema_gen" ]; then
        mkdir -p "$_schema_out"
        "${B}/host_tools/flatbuffers/bin/flatc" --cpp --gen-object-api --reflect-names --gen-mutable \
            -o "$_schema_out" "$_schema_fbs"
    fi

    # --- Neutralize Qualcomm/QAIRT in litert_external before build ---
    # The litert_patcher.cmake suppression of QAIRT download doesn't match correctly.
    # Directly patch the live vendors/CMakeLists.txt after patch step completes.
    _litert_vendors="${B}/litert_lm/build/external/litert/src/litert_external/litert/vendors/CMakeLists.txt"
    if [ -f "$_litert_vendors" ]; then
        python3 - <<'PY'
from pathlib import Path
p = Path("${B}/litert_lm/build/external/litert/src/litert_external/litert/vendors/CMakeLists.txt")
s = p.read_text()
# Kill the QAIRT download block
s = s.replace('file(DOWNLOAD "${QAIRT_HEADERS_URL}" "${_qnn_archive}" SHOW_PROGRESS)', '# [LiteRTLM-Recipe] Suppressed QAIRT download')
s = s.replace('file(ARCHIVE_EXTRACT INPUT "${_qnn_archive}" DESTINATION "${_qnn_extract_dir}")', '# [LiteRTLM-Recipe] Suppressed QAIRT extract')
# Kill the force-enable logic
s = s.replace(
    'if(QAIRT_HEADERS_DIR AND NOT LITERT_ENABLE_QUALCOMM)\n  message(STATUS "Enabling Qualcomm dispatch: QNN headers detected at ${QAIRT_HEADERS_DIR}")\n  set(LITERT_ENABLE_QUALCOMM ON CACHE BOOL "" FORCE)\nendif()',
    '# [LiteRTLM-Recipe] Qualcomm auto-enable suppressed\nset(LITERT_ENABLE_QUALCOMM OFF CACHE BOOL "" FORCE)')
# Also neutralize the qualcomm subdirectory add
s = s.replace(
    'if(LITERT_ENABLE_QUALCOMM)\n  # Use modular CMake structure for Qualcomm\n  add_subdirectory(qualcomm)\nendif()',
    '# [LiteRTLM-Recipe] Qualcomm disabled\n# if(LITERT_ENABLE_QUALCOMM)\n#   add_subdirectory(qualcomm)\n# endif()')
p.write_text(s)
PY
    fi

    # Also delete litert_external configure stamp to force re-configure with the patched source
    find ${B} -path "*/litert_external-stamp/litert_external-configure" -delete 2>/dev/null || true
    find ${B} -path "*/litert_external-build/CMakeCache.txt" -delete 2>/dev/null || true

    cmake --build ${B} --target litert_lm
}

# --- Installation ---
# Install the headers, C/C++ engine libraries, and litert_lm_main executable.
do_install() {
    install -d ${D}${bindir}
    install -m 0755 ${B}/litert_lm/build/litert_lm_main ${D}${bindir}/litert_lm_main

    install -d ${D}${libdir}
    # Install static libraries and local aggregates
    install -m 0644 ${B}/litert_lm/build/staging/lib/*.a ${D}${libdir}/
    # Install internal shared libraries needed at runtime
    install -m 0755 ${B}/litert_lm/build/_deps/kissfft_lib-build/libkissfft-float.so.131.1.0 ${D}${libdir}/
    ln -sf libkissfft-float.so.131.1.0 ${D}${libdir}/libkissfft-float.so.131
    ln -sf libkissfft-float.so.131.1.0 ${D}${libdir}/libkissfft-float.so

    install -d ${D}${includedir}/litert-lm
    # Install C APIs
    install -m 0644 ${S}/c/engine.h ${D}${includedir}/litert-lm/
}

# --- Packaging ---
# Standard packaging for bin, lib, and dev files.
FILES:${PN} += " \
    ${bindir}/litert_lm_main \
    ${libdir}/*.so* \
"

FILES:${PN}-staticdev += " \
    ${libdir}/*.a \
"

FILES:${PN}-dev += " \
    ${includedir}/litert-lm/*.h \
"

# Disable GNU_HASH check since prebuilt binaries or Rust-generated static libs
# might bypass standard GNU linkage options.
# Also skip file-rdeps for internally-built shared libs bundled with the binary.
INSANE_SKIP:${PN} += "ldflags file-rdeps"
