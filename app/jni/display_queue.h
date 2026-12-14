// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <sys/socket.h>
#include "../../kernel/display_link.h"

// Only the listener reads this SOCK_SEQPACKET socket. During fling pacing, look
// past the current frame's optional timing report. Save it for normal reporting
// after dispatch. Leave frames, fences and buffer registrations to the receiver.
static inline int newer_frame_queued(int fd, struct DisplayPacket* timing) {
  struct DisplayPacket next;
  struct iovec iov = {&next, sizeof next};
  struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1};
  if (recvmsg(fd, &msg, MSG_PEEK | MSG_DONTWAIT) != sizeof next || (msg.msg_flags & MSG_TRUNC)) return 0;
  if (next.magic == kDisplayFrame) return 1;
  if (next.magic != kDisplayFrameTiming || (msg.msg_flags & MSG_CTRUNC)) return 0;
  if (recv(fd, timing, sizeof *timing, MSG_DONTWAIT) != sizeof *timing) return 0;
  return recv(fd, &next, sizeof next, MSG_PEEK | MSG_DONTWAIT | MSG_TRUNC) == sizeof next &&
         next.magic == kDisplayFrame;
}

// Frame delivery accounting for the GPU display link. Each stage is counted
// separately so a skipped (superseded) frame can never inflate the submitted
// count, and a commit can never be read as physical presentation:
//   submitted <= eligible <= received
//   committed <= submitted   (where the commit callback is observable)
//   skipped + submitted + outstanding == eligible
struct FrameAccounting {
  long received;    // frame packets read from the host
  long eligible;    // received with a known buffer and a layer to show it on
  long skipped;     // eligible but superseded before submission
  long invalid;     // received naming an unknown buffer, or malformed
  long no_layer;    // received with a known buffer but no layer yet
  long submitted;   // buffer transactions applied to SurfaceFlinger
  long committed;   // submitted transactions whose commit callback fired
};

static inline void frame_accounting_received(struct FrameAccounting* a, int known_buffer,
                                             int has_layer, int skip) {
  ++a->received;
  if (!known_buffer) {
    ++a->invalid;
    return;
  }
  if (!has_layer) {
    ++a->no_layer;
    return;
  }
  ++a->eligible;
  if (skip) ++a->skipped;
}

static inline int frame_accounting_consistent(const struct FrameAccounting* a,
                                              int commit_observable) {
  if (a->eligible > a->received || a->submitted > a->eligible) return 0;
  if (a->skipped > a->eligible || a->submitted > a->eligible - a->skipped) return 0;
  if (commit_observable && a->committed > a->submitted) return 0;
  return a->invalid + a->no_layer + a->eligible == a->received;
}
