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
