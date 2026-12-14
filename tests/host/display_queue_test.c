// SPDX-License-Identifier: GPL-3.0-or-later
// Linux: cc -Wall -Wextra -Werror tests/host/display_queue_test.c -o /tmp/display_queue_test
#include <assert.h>
#include <string.h>
#include <unistd.h>
#include "../../app/jni/display_queue.h"

int main(void) {
  int pair[2];
  assert(socketpair(AF_UNIX, SOCK_SEQPACKET, 0, pair) == 0);
  int tx = pair[0], rx = pair[1];
  struct DisplayPacket timing = {kDisplayFrameTiming, 12345, 0, 16666666, 42};
  struct DisplayPacket frame = {.magic = kDisplayFrame, .c = 2};
  struct DisplayPacket buffer = {.magic = kDisplayBuffer};
  struct DisplayPacket saved = {0}, next;
  assert(!newer_frame_queued(rx, &saved));
  assert(send(tx, &frame, sizeof frame, 0) == sizeof frame);
  assert(newer_frame_queued(rx, &saved) && !saved.magic);
  assert(recv(rx, &next, sizeof next, 0) == sizeof next && next.c == 2);

  // Timing alone cannot supersede the last frame. A registration is also a barrier.
  assert(send(tx, &timing, sizeof timing, 0) == sizeof timing);
  assert(!newer_frame_queued(rx, &saved) && !memcmp(&saved, &timing, sizeof saved));
  assert(send(tx, &timing, sizeof timing, 0) == sizeof timing);
  assert(send(tx, &buffer, sizeof buffer, 0) == sizeof buffer);
  assert(!newer_frame_queued(rx, &saved));
  assert(recv(rx, &next, sizeof next, 0) == sizeof next && next.magic == kDisplayBuffer);

  // Frame 1 was just received. Its timing masks frame 2 from the old single peek.
  int pipefd[2];
  assert(pipe(pipefd) == 0);
  frame.d = kDisplayAcquireFence;
  struct iovec iov = {&frame, sizeof frame};
  _Alignas(struct cmsghdr) char control[CMSG_SPACE(sizeof(int))] = {0};
  struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = control, .msg_controllen = sizeof control};
  struct cmsghdr* c = CMSG_FIRSTHDR(&msg);
  c->cmsg_level = SOL_SOCKET;
  c->cmsg_type = SCM_RIGHTS;
  c->cmsg_len = CMSG_LEN(sizeof(int));
  memcpy(CMSG_DATA(c), pipefd, sizeof(int));
  assert(send(tx, &timing, sizeof timing, 0) == sizeof timing);
  assert(sendmsg(tx, &msg, 0) == sizeof frame);
  close(pipefd[0]);
  assert(recv(rx, &next, sizeof next, MSG_PEEK | MSG_DONTWAIT) == sizeof next && next.magic != kDisplayFrame);
  saved.magic = 0;
  assert(newer_frame_queued(rx, &saved) && !memcmp(&saved, &timing, sizeof saved));
  iov.iov_base = &next;
  memset(control, 0, sizeof control);
  assert(recvmsg(rx, &msg, 0) == sizeof next && !memcmp(&next, &frame, sizeof frame));
  assert(CMSG_FIRSTHDR(&msg) && c->cmsg_type == SCM_RIGHTS);
  int received;
  memcpy(&received, CMSG_DATA(c), sizeof received);
  char byte;
  assert(write(pipefd[1], "x", 1) == 1 && read(received, &byte, 1) == 1 && byte == 'x');
  close(received);
  close(pipefd[1]);
  close(rx);
  close(tx);

  // Accounting: skipped frames are received and eligible, never submitted;
  // commits stay bounded by submissions; unknown buffers are invalid.
  struct FrameAccounting a = {0};
  frame_accounting_received(&a, 1, 1, 0);  // submitted below
  frame_accounting_received(&a, 1, 1, 1);  // superseded
  frame_accounting_received(&a, 1, 1, 1);  // superseded
  frame_accounting_received(&a, 0, 1, 0);  // unknown buffer
  frame_accounting_received(&a, 1, 0, 0);  // no layer yet
  ++a.submitted;
  ++a.committed;
  assert(a.received == 5 && a.eligible == 3 && a.skipped == 2 && a.invalid == 1 &&
         a.no_layer == 1 && a.submitted == 1 && a.committed == 1);
  assert(frame_accounting_consistent(&a, 1));
  ++a.committed;  // a commit without a submission is inconsistent
  assert(!frame_accounting_consistent(&a, 1));
  assert(frame_accounting_consistent(&a, 0));  // unobservable commits are not judged
}
