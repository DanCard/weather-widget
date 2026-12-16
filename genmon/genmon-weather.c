#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

/**
 * Lightweight IPC client for Linux desktop panels (XFCE Genmon, Waybar, Polybar, KDE Command
 * Output, i3blocks, scripts). Connects to the running Weather Widget desktop daemon via a Unix
 * Domain Socket, prints the cached formatted output, and exits with zero JVM startup overhead.
 */

enum panel_format {
    FMT_GENMON = 0,
    FMT_WAYBAR,
    FMT_POLYBAR,
    FMT_PLAIN,
    FMT_JSON
};

static const char *format_wire_name(enum panel_format fmt) {
    switch (fmt) {
        case FMT_WAYBAR:  return "waybar";
        case FMT_POLYBAR: return "polybar";
        case FMT_PLAIN:   return "plain";
        case FMT_JSON:    return "json";
        case FMT_GENMON:
        default:          return "genmon";
    }
}

static int parse_format(const char *s, enum panel_format *out) {
    if (!s) return 0;
    if (strcmp(s, "genmon") == 0)  { *out = FMT_GENMON;  return 1; }
    if (strcmp(s, "waybar") == 0)  { *out = FMT_WAYBAR;  return 1; }
    if (strcmp(s, "polybar") == 0) { *out = FMT_POLYBAR; return 1; }
    if (strcmp(s, "plain") == 0)   { *out = FMT_PLAIN;   return 1; }
    if (strcmp(s, "json") == 0)    { *out = FMT_JSON;    return 1; }
    return 0;
}

static void print_usage(const char *prog) {
    printf(
        "Usage: %s [--format <genmon|waybar|polybar|plain|json>] [--show] [--help]\n"
        "\n"
        "Reads the cached weather readout from the running Weather Widget desktop daemon.\n"
        "\n"
        "Options:\n"
        "  --format <fmt>  Output format (default: genmon).\n"
        "                  genmon  XFCE Generic Monitor Pango XML\n"
        "                  waybar  Waybar custom module JSON\n"
        "                  polybar Polybar color markup\n"
        "                  plain   Single-line plain text (KDE / i3blocks / scripts)\n"
        "                  json    Structured JSON fields\n"
        "  --show          Signal the running desktop daemon to open the weather popup.\n"
        "  -h, --help      Show this help message.\n",
        prog
    );
}

static int resolve_app_dir(char *out, size_t out_size) {
    const char *data_home = getenv("XDG_DATA_HOME");
    const char *home = getenv("HOME");
    int written = -1;
    if (data_home && data_home[0] != '\0') {
        written = snprintf(out, out_size, "%s/weather-widget", data_home);
    } else if (home && home[0] != '\0') {
        written = snprintf(out, out_size, "%s/.local/share/weather-widget", home);
    }
    return written > 0 && (size_t)written < out_size;
}

static int trigger_show(void) {
    char app_dir[4096];
    char show_path[4200];
    if (!resolve_app_dir(app_dir, sizeof(app_dir))) {
        fprintf(stderr, "weather-widget-panel: HOME/XDG_DATA_HOME not set\n");
        return 1;
    }
    // Best-effort mkdir; directory normally exists whenever the daemon is running.
    mkdir(app_dir, 0755);
    int n = snprintf(show_path, sizeof(show_path), "%s/.show", app_dir);
    if (n <= 0 || (size_t)n >= sizeof(show_path)) {
        return 1;
    }
    int fd = open(show_path, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd < 0) {
        fprintf(stderr, "weather-widget-panel: failed to touch %s: %s\n", show_path, strerror(errno));
        return 1;
    }
    close(fd);
    return 0;
}

static void print_fallback(enum panel_format fmt) {
    switch (fmt) {
        case FMT_WAYBAR:
            printf("{\"text\":\"--\",\"tooltip\":\"Weather Widget: App not running\",\"class\":\"disconnected\"}\n");
            break;
        case FMT_POLYBAR:
            printf("%%{F#888888}--%%{F-}\n");
            break;
        case FMT_PLAIN:
            printf("--\n");
            break;
        case FMT_JSON:
            printf("{\"status\":\"disconnected\",\"temp\":null,\"unit\":\"F\",\"tempText\":\"--\",\"delta\":null,\"deltaText\":null,\"text\":\"--\",\"tooltip\":\"Weather Widget: App not running\",\"detail\":\"no data\",\"age\":\"unknown\"}\n");
            break;
        case FMT_GENMON:
        default:
            printf("<txt><span font='Sans Bold 10' foreground='#888888' line_height='0.6'>--</span></txt>\n");
            printf("<tool>Weather Widget: App not running</tool>\n");
            printf("<txtclick>#</txtclick>\n");
            break;
    }
}

int main(int argc, char **argv) {
    enum panel_format fmt = FMT_GENMON;

    for (int i = 1; i < argc; i++) {
        const char *arg = argv[i];
        if (strcmp(arg, "-h") == 0 || strcmp(arg, "--help") == 0) {
            print_usage(argv[0]);
            return 0;
        } else if (strcmp(arg, "--show") == 0 || strcmp(arg, "show") == 0) {
            return trigger_show();
        } else if (strcmp(arg, "--format") == 0 || strcmp(arg, "-f") == 0) {
            if (i + 1 >= argc || !parse_format(argv[++i], &fmt)) {
                fprintf(stderr, "weather-widget-panel: invalid format (expected genmon|waybar|polybar|plain|json)\n");
                return 2;
            }
        } else if (strncmp(arg, "--format=", 9) == 0) {
            if (!parse_format(arg + 9, &fmt)) {
                fprintf(stderr, "weather-widget-panel: invalid format '%s' (expected genmon|waybar|polybar|plain|json)\n", arg + 9);
                return 2;
            }
        } else {
            fprintf(stderr, "weather-widget-panel: unknown argument '%s' (try --help)\n", arg);
            return 2;
        }
    }

    struct sockaddr_un addr;
    int fd;
    char app_dir[4096];
    char buf[8192];
    size_t total = 0;
    ssize_t n;

    if (!resolve_app_dir(app_dir, sizeof(app_dir))) {
        print_fallback(fmt);
        return 0;
    }

    if ((fd = socket(AF_UNIX, SOCK_STREAM, 0)) == -1) {
        print_fallback(fmt);
        return 0;
    }

    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;

    const char *sock_name = (fmt == FMT_GENMON) ? "weather.sock" : "weather-panel.sock";
    int path_len = snprintf(addr.sun_path, sizeof(addr.sun_path), "%s/%s", app_dir, sock_name);
    if (path_len <= 0 || (size_t)path_len >= sizeof(addr.sun_path)) {
        close(fd);
        print_fallback(fmt);
        return 0;
    }

    // Bound the wait so panels can't hang on a frozen app, while staying well clear of a cold serve.
    struct timeval tv;
    tv.tv_sec = 2;
    tv.tv_usec = 0;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, (const char *)&tv, sizeof tv);
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, (const char *)&tv, sizeof tv);

    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) == -1) {
        close(fd);
        print_fallback(fmt);
        return 0;
    }

    if (fmt != FMT_GENMON) {
        char req[32];
        int req_len = snprintf(req, sizeof(req), "%s\n", format_wire_name(fmt));
        if (req_len <= 0 || write(fd, req, (size_t)req_len) != req_len) {
            close(fd);
            print_fallback(fmt);
            return 0;
        }
    }

    // Buffer the entire response before printing so a mid-stream timeout never emits partial markup/JSON.
    while (total < sizeof(buf) - 1 &&
           (n = read(fd, buf + total, sizeof(buf) - 1 - total)) > 0) {
        total += (size_t)n;
    }
    close(fd);

    if (total == 0) {
        print_fallback(fmt);
        return 0;
    }

    buf[total] = '\0';
    printf("%s", buf);
    return 0;
}
