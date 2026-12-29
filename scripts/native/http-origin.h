/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 * Copyright (C) 2026 kvelzer and contributors
 *
 * Scoped HTTP header origin check for mpvTV.
 */
#ifndef MPVTV_HTTP_ORIGIN_H
#define MPVTV_HTTP_ORIGIN_H
static int mpvtv_http_same_origin(const char *origin, const char *protocol,
                                  const char *hostname, int port)
{
    char expected_protocol[10], expected_host[1024];
    int expected_port;
    if (!origin || !origin[0]) return 1;
    av_url_split(expected_protocol, sizeof(expected_protocol), NULL, 0,
                 expected_host, sizeof(expected_host), &expected_port, NULL, 0, origin);
    if (!expected_host[0] || strlen(expected_host) > 253 || !hostname[0] || strlen(hostname) > 253)
        return 0;
    if (av_strcasecmp(expected_protocol, "http") && av_strcasecmp(expected_protocol, "https")) return 0;
    if (expected_port < 0) expected_port = !av_strcasecmp(expected_protocol, "https") ? 443 : 80;
    if (port < 0) port = !av_strcasecmp(protocol, "https") ? 443 : 80;
    return !av_strcasecmp(expected_protocol, protocol) && !av_strcasecmp(expected_host, hostname)
        && expected_port == port;
}
#endif
