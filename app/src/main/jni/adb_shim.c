#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#define PROTOCOL_MAGIC "ADB-AUTOMATIC/1"
#define MAX_RESPONSE_BYTES (512ULL * 1024ULL * 1024ULL)

static int write_all(int fd, const void *buffer, size_t length) {
    const unsigned char *cursor = (const unsigned char *)buffer;
    while (length > 0) {
        ssize_t written = write(fd, cursor, length);
        if (written < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -1;
        }
        if (written == 0) {
            return -1;
        }
        cursor += written;
        length -= (size_t)written;
    }
    return 0;
}

static int read_exact(int fd, void *buffer, size_t length) {
    unsigned char *cursor = (unsigned char *)buffer;
    while (length > 0) {
        ssize_t count = read(fd, cursor, length);
        if (count < 0) {
            if (errno == EINTR) {
                continue;
            }
            return -1;
        }
        if (count == 0) {
            return -1;
        }
        cursor += count;
        length -= (size_t)count;
    }
    return 0;
}

static int connect_loopback(int port) {
    struct sockaddr_in address;
    int socket_fd = socket(AF_INET, SOCK_STREAM, 0);
    if (socket_fd < 0) {
        return -1;
    }

    memset(&address, 0, sizeof(address));
    address.sin_family = AF_INET;
    address.sin_port = htons((uint16_t)port);
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);

    for (int attempt = 0; attempt < 100; attempt++) {
        if (connect(socket_fd, (struct sockaddr *)&address, sizeof(address)) == 0) {
            return socket_fd;
        }
        if (errno != EINTR && errno != ECONNREFUSED) {
            break;
        }
        usleep(20 * 1000);
    }

    close(socket_fd);
    return -1;
}

static size_t decimal_length(int value) {
    char buffer[16];
    int count = snprintf(buffer, sizeof(buffer), "%d", value);
    return count > 0 ? (size_t)count : 1;
}

static int send_request(int socket_fd, int argc, char **argv) {
    const char *token = getenv("ADB_AUTOMATIC_TOKEN");
    if (token == NULL || token[0] == '\0') {
        return -1;
    }

    int argument_count = argc > 1 ? argc - 1 : 0;
    size_t total = sizeof(PROTOCOL_MAGIC) + strlen(token) + decimal_length(argument_count) + 3;
    for (int index = 1; index < argc; index++) {
        total += strlen(argv[index]) + 1;
    }

    unsigned char *request = (unsigned char *)malloc(total);
    if (request == NULL) {
        return -1;
    }

    size_t offset = 0;
    size_t magic_length = sizeof(PROTOCOL_MAGIC);
    memcpy(request + offset, PROTOCOL_MAGIC, magic_length);
    offset += magic_length;

    size_t token_length = strlen(token) + 1;
    memcpy(request + offset, token, token_length);
    offset += token_length;

    int count_length = snprintf((char *)request + offset, total - offset, "%d", argument_count);
    if (count_length < 0) {
        free(request);
        return -1;
    }
    offset += (size_t)count_length + 1;

    for (int index = 1; index < argc; index++) {
        size_t length = strlen(argv[index]) + 1;
        memcpy(request + offset, argv[index], length);
        offset += length;
    }

    int result = write_all(socket_fd, request, offset);
    free(request);
    if (result != 0) {
        return -1;
    }
    shutdown(socket_fd, SHUT_WR);
    return 0;
}

static uint64_t read_u64(const unsigned char *buffer) {
    uint64_t value = 0;
    for (int index = 0; index < 8; index++) {
        value = (value << 8) | buffer[index];
    }
    return value;
}

static int copy_stream(int socket_fd, int output_fd, uint64_t length) {
    unsigned char buffer[16384];
    while (length > 0) {
        size_t chunk = length > sizeof(buffer) ? sizeof(buffer) : (size_t)length;
        if (read_exact(socket_fd, buffer, chunk) != 0) {
            return -1;
        }
        if (write_all(output_fd, buffer, chunk) != 0) {
            return -1;
        }
        length -= chunk;
    }
    return 0;
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);

    const char *port_text = getenv("ADB_AUTOMATIC_PORT");
    if (port_text == NULL || port_text[0] == '\0') {
        fprintf(stderr, "adb: ADB_AUTOMATIC_PORT is not set\n");
        return 1;
    }

    char *end = NULL;
    long port = strtol(port_text, &end, 10);
    if (end == port_text || *end != '\0' || port <= 0 || port > 65535) {
        fprintf(stderr, "adb: invalid ADB_AUTOMATIC_PORT\n");
        return 1;
    }

    int socket_fd = connect_loopback((int)port);
    if (socket_fd < 0) {
        fprintf(stderr, "adb: unable to reach ADB Automatic runtime\n");
        return 1;
    }

    if (send_request(socket_fd, argc, argv) != 0) {
        fprintf(stderr, "adb: unable to send command to ADB Automatic runtime\n");
        close(socket_fd);
        return 1;
    }

    unsigned char header[20];
    if (read_exact(socket_fd, header, sizeof(header)) != 0) {
        fprintf(stderr, "adb: ADB Automatic runtime closed the connection\n");
        close(socket_fd);
        return 1;
    }

    int32_t exit_code =
        (int32_t)((uint32_t)header[0] << 24 |
                  (uint32_t)header[1] << 16 |
                  (uint32_t)header[2] << 8 |
                  (uint32_t)header[3]);
    uint64_t stdout_length = read_u64(header + 4);
    uint64_t stderr_length = read_u64(header + 12);
    if (stdout_length > MAX_RESPONSE_BYTES || stderr_length > MAX_RESPONSE_BYTES) {
        fprintf(stderr, "adb: invalid response length from ADB Automatic runtime\n");
        close(socket_fd);
        return 1;
    }

    if (copy_stream(socket_fd, STDOUT_FILENO, stdout_length) != 0 ||
        copy_stream(socket_fd, STDERR_FILENO, stderr_length) != 0) {
        fprintf(stderr, "adb: truncated response from ADB Automatic runtime\n");
        close(socket_fd);
        return 1;
    }

    close(socket_fd);
    if (exit_code < 0) {
        return 1;
    }
    return exit_code & 0xFF;
}
