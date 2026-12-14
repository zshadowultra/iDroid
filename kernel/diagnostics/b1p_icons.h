// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <string_view>

namespace b1p {

// The path names a store or a file in it. Neither its path nor an fd identifies an icon.
constexpr bool icons_cache_path(std::string_view host_path, std::string_view guest_root) {
  if (guest_root.empty() || !host_path.starts_with(guest_root)) return false;
  host_path.remove_prefix(guest_root.size());
  constexpr std::string_view private_var = "/private/var/";
  if (host_path.starts_with(private_var)) host_path.remove_prefix(8);  // Strip /private.
  constexpr std::string_view store = "/var/mobile/Library/Caches/com.apple.IconsCache";
  return host_path == store || (host_path.starts_with(store) && host_path[store.size()] == '/');
}

} // namespace b1p
