#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later

"""Check fork-owned GPU host marker placement without an Android runtime."""

from pathlib import Path


SOURCE = (Path(__file__).resolve().parents[3] / "gpu/host/gpu-host.cpp").read_text(encoding="utf-8")


def ordered(source, *markers):
    position = 0
    for marker in markers:
        index = source.find(marker, position)
        assert index >= 0, f"missing or out-of-order marker: {marker}"
        position = index + len(marker)


def main():
    helpers = SOURCE[SOURCE.index("void say("):SOURCE.index("#define VERBOSE")]
    entry = SOURCE[SOURCE.index("int main(int argc, char** argv)"):]
    creation = SOURCE[SOURCE.index('say("stage name=runtime_device_detection'):]

    ordered(helpers, 'fprintf(stderr, "gpu-host: %s\\n", all.c_str())',
            'fprintf(stderr, "gpu-host: %s\\n", line)', 'fflush(stderr)',
            'say("stage name=%s phase=begin", name)', 'return StartupClock::now()',
            'std::chrono::microseconds', 'phase=end elapsed_us=%lld result=%s')
    ordered(entry, 'say("starting pid=%ld"', 'start_signal_thread()',
            'stage_begin("driver_selection")', 'idroid::driver::init_vulkan_driver(',
            'stage_end("driver_selection"', 'stage_begin("decoder_init")',
            'idroid::video::probe_hardware_decoders(', 'stage_end("decoder_init"',
            'stage_begin("device_profile_detection")', 'DeviceProfile::detect_current(',
            'stage_end("device_profile_detection"', 'name=device_profile_detection coverage=not_exercised',
            'stage_begin("driver_shim_load")', 'use_driver(driver, adapt)', 'stage_end("driver_shim_load"',
            'admission shim_requested=1 shim_loaded=%d adapter_requested=%d adapter_loaded=%d',
            'return terminal("driver_shim_failed", 1)')
    ordered(creation, 'coverage=unavailable reason=inside_device_create',
            'stage_begin("device_create")', 'rvg_graphics_device_create(&config, &device_)',
            'stage_end("device_create"', 'say("device-create status=',
            'if (status != RVG_OK || !device_)', 'return false;')
    ordered(entry, 'listen(listener, 64)', 'if (!host.start(',
            'return terminal("host_start_failed", 1)', 'started.store(true, std::memory_order_release)',
            'say("ready")', 'say("listening on %s", path)', 'accept4(listener,')
    assert SOURCE.count('say("ready")') == 1, "unexpected second readiness marker"
    # Shim reporting must match the load condition: bundled driver, adapter, or both.
    # Adapter requested/loaded never claim active (a Vulkan 1.3 driver is left alone).
    ordered(entry, 'shim_requested=%d adapter_requested=%d', '(driver != nullptr || adapt)',
            'if (driver || adapt)', 'use_driver(driver, adapt)',
            'adapter_active=%s', 'return terminal("driver_shim_failed", 1)')
    assert "adapter_active=1" not in SOURCE and 'adapter_active=%d' not in SOURCE
    # Shader OFF precedence: the decision is taken from the environment before
    # any --shaders-dir value can be written back, and the old unconditional
    # overwrite is gone.
    ordered(entry, 'shader_dir_decide(getenv("IDROID_SHADER_REPLACE")',
            'setenv("IDROID_SHADERS_DIR", shader_dir.dir, 1)',
            'setenv("IDROID_SHADERS_DIR", "0", 1)',
            'shader_resolver_state=not_wired shader_resolver_calls=0',
            'stage_begin("driver_selection")')
    assert 'setenv("IDROID_SHADERS_DIR", shaders_dir, 1)' not in SOURCE
    print("B1-P probe: 6 GPU host source-order checks passed (runtime confirmation pending)")


if __name__ == "__main__":
    main()
