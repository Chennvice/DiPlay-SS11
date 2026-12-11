#include "btstack_memory.h"
#include "btstack_event.h"
#include "btstack_util.h"
#include "btstack_run_loop.h"
#include "gap.h"
#include "hci.h"
#include "hci_transport_h4.h"
#include "l2cap.h"
#include "classic/rfcomm.h"
#include "classic/sdp_client_rfcomm.h"
#include "classic/sdp_server.h"
#include "classic/spp_server.h"
#include "classic/btstack_link_key_db_tlv.h"
#include "btstack_tlv_posix.h"
#include <sys/stat.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <sys/prctl.h>
#include <stddef.h>
#include <unistd.h>
#include "btstack_run_loop_posix.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static bd_addr_t phone;
static bd_addr_t local_address;
static int configure_address;
static int pairing_mode;
static btstack_timer_source_t app_watch;
static int relay_fd = -1;
static btstack_data_source_t relay_source;
static size_t to_phone_used;
static size_t to_app_used;
static uint16_t relay_mtu;
static uint8_t to_phone[990];
static uint8_t to_app[65536];
static btstack_tlv_posix_t key_store;
static btstack_timer_source_t retry_timer;
static const char * const key_file = "/data/local/ss11-iap2/bond.tlv";

static void set_mtk_address(bd_addr_t address, uint8_t *command) {
    command[0] = 0x1a;
    command[1] = 0xfc;
    command[2] = 6;
    reverse_bd_addr(address, command + 3);
}

static const btstack_chipset_t mediatek = {
    .name = "MediaTek STP",
    .set_bd_addr_command = set_mtk_address,
};
static const uint8_t iap2_uuid[] = {
    0x00, 0x00, 0x00, 0x00, 0xde, 0xca, 0xfa, 0xde,
    0xde, 0xca, 0xde, 0xaf, 0xde, 0xca, 0xca, 0xfe
};
static const uint8_t accessory_uuid[] = {
    0x00, 0x00, 0x00, 0x00, 0xde, 0xca, 0xfa, 0xde,
    0xde, 0xca, 0xde, 0xaf, 0xde, 0xca, 0xca, 0xff
};
static const char local_name[] = "DiPlay Wireless";
static uint8_t inquiry_response[240];
static uint8_t service_record[192];
static uint16_t active_rfcomm;
static uint8_t detect[] = {0xff, 0x55, 0x02, 0x00, 0xee, 0x10};
static btstack_packet_callback_registration_t controller_events;
static btstack_timer_source_t deadline;
static uint8_t rfcomm_channel;
static size_t matched;


static void relay_error(const char *message) {
    puts(message);
    exit(7);
}

static void write_app(void) {
    if (!to_app_used) return;
    ssize_t sent = send(relay_fd, to_app, to_app_used, MSG_DONTWAIT | MSG_NOSIGNAL);
    if (sent < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) return;
        relay_error("App-side iAP2 socket closed");
    }
    to_app_used -= (size_t)sent;
    memmove(to_app, to_app + sent, to_app_used);
    if (!to_app_used) btstack_run_loop_disable_data_source_callbacks(&relay_source, DATA_SOURCE_CALLBACK_WRITE);
}

static void queue_app(const uint8_t *data, size_t size) {
    if (size > sizeof(to_app) - to_app_used) relay_error("App-side iAP2 queue is full");
    memcpy(to_app + to_app_used, data, size);
    to_app_used += size;
    btstack_run_loop_enable_data_source_callbacks(&relay_source, DATA_SOURCE_CALLBACK_WRITE);
    write_app();
}

static void relay_io(btstack_data_source_t *source, btstack_data_source_callback_type_t type) {
    if (type == DATA_SOURCE_CALLBACK_WRITE) {
        write_app();
        return;
    }
    ssize_t count = recv(relay_fd, to_phone, relay_mtu, MSG_DONTWAIT);
    if (count == 0) {
        puts("DiPlay released the iAP2 Bluetooth channel");
        exit(0);
    }
    if (count < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) return;
        relay_error("Could not read app-side iAP2 socket");
    }
    btstack_run_loop_disable_data_source_callbacks(source, DATA_SOURCE_CALLBACK_READ);
    to_phone_used = (size_t)count;
    rfcomm_request_can_send_now_event(active_rfcomm);
}

static void check_app(btstack_timer_source_t *timer) {
    struct pollfd connection = { .fd = relay_fd, .events = POLLRDHUP };
    int result = poll(&connection, 1, 0);
    if (result > 0 && (connection.revents & (POLLRDHUP | POLLHUP | POLLERR | POLLNVAL))) {
        puts("DiPlay released the app-side iAP2 socket");
        exit(0);
    }
    if (result < 0 && errno != EINTR) relay_error("Could not monitor the app-side iAP2 socket");
    btstack_run_loop_set_timer(timer, 200);
    btstack_run_loop_add_timer(timer);
}

static void acquire_radio(void) {
    pid_t child = fork();
    if (child < 0) relay_error("Could not run OEM Bluetooth lease");
    if (child == 0) {
        execl("/system/bin/sh", "sh", "/data/local/ss11-iap2/lease.sh", "acquire", (char *)NULL);
        _exit(127);
    }
    int status;
    pid_t finished;
    do {
        finished = waitpid(child, &status, 0);
    } while (finished < 0 && errno == EINTR);
    if (finished != child || !WIFEXITED(status) || WEXITSTATUS(status) != 0) {
        relay_error("OEM Bluetooth did not grant the controller lease");
    }
    puts("OEM Bluetooth controller lease acquired");
}

static uint8_t hotspot_channel(void) {
    int capture[2];
    if (pipe(capture) < 0) return 0;
    pid_t child = fork();
    if (child != 0) close(capture[1]);
    if (child < 0) {
        close(capture[0]);
        return 0;
    }
    if (child == 0) {
        close(capture[0]);
        if (dup2(capture[1], STDOUT_FILENO) < 0) _exit(127);
        close(capture[1]);
        execlp("busybox", "busybox", "timeout", "-t", "1", "/system/bin/hostapd_cli",
               "-p", "/data/misc/wifi/hostapd", "-i", "ap0", "status", (char *)NULL);
        _exit(127);
    }

    unsigned int channel = 0;
    FILE *status_output = fdopen(capture[0], "r");
    if (status_output != NULL) {
        char line[128];
        while (fgets(line, sizeof(line), status_output) != NULL) {
            if (sscanf(line, "channel=%u", &channel) == 1) break;
        }
        fclose(status_output);
    } else {
        close(capture[0]);
    }
    pid_t finished;
    do {
        finished = waitpid(child, NULL, 0);
    } while (finished < 0 && errno == EINTR);
    return channel <= 196 ? (uint8_t)channel : 0;
}

static int authorized_client(uid_t uid) {
    static const char name[] = "com.shihab.diplay.repair1.ss11-iap2";
    struct sockaddr_un endpoint = { .sun_family = AF_UNIX };
    memcpy(endpoint.sun_path + 1, name, sizeof(name) - 1);
    int listener = socket(AF_UNIX, SOCK_STREAM, 0);
    if (listener < 0) relay_error("Could not open app-side iAP2 socket");
    if (bind(listener, (struct sockaddr *)&endpoint,
             offsetof(struct sockaddr_un, sun_path) + sizeof(name)) < 0 || listen(listener, 3) < 0) {
        relay_error("Could not listen for the DiPlay application");
    }
    puts("Waiting for DiPlay");
    for (;;) {
        int client = accept(listener, NULL, NULL);
        if (client < 0) {
            if (errno == EINTR) continue;
            relay_error("Error accepting app-side iAP2 socket");
        }
        struct ucred credentials;
        struct stat package;
        socklen_t length = sizeof(credentials);
        struct timeval timeout = { .tv_sec = 2 };
        if (getsockopt(client, SOL_SOCKET, SO_PEERCRED, &credentials, &length) == 0 &&
                credentials.uid == uid &&
                stat("/data/data/com.shihab.diplay.repair1", &package) == 0 &&
                package.st_uid == uid &&
                setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) == 0) {
            char request;
            if (recv(client, &request, 1, MSG_WAITALL) == 1) {
                if (request == 'I') {
                    char local[18];
                    snprintf(local, sizeof(local), "%s", bd_addr_to_str(local_address));
                    send(client, local, 17, MSG_NOSIGNAL);
                } else if (request == 'W') {
                    const uint8_t channel = hotspot_channel();
                    send(client, &channel, sizeof(channel), MSG_NOSIGNAL);
                } else if (request == 'C') {
                    char address[18] = {0};
                    bd_addr_t target;
                    if (recv(client, address, 17, MSG_WAITALL) == 17 &&
                            sscanf_bd_addr(address, target) && memcmp(phone, target, sizeof(target)) == 0) {
                        close(listener);
                        return client;
                    }
                }
            }
        }
        close(client);
    }
}
static void on_timeout(btstack_timer_source_t *timer) {
    (void)timer;
    puts("Probe timed out");
    exit(5);
}

static void on_event(uint8_t type, uint16_t channel, uint8_t *packet, uint16_t size);

static void query_phone(btstack_timer_source_t *timer) {
    (void)timer;
    rfcomm_channel = 0;
    int status = sdp_client_query_rfcomm_channel_and_name_for_uuid128(on_event, phone, iap2_uuid);
    if (status) { printf("Could not start SDP: 0x%02x\n", status); exit(2); }
}

static void on_event(uint8_t type, uint16_t channel, uint8_t *packet, uint16_t size) {
    (void)channel;
    if (type == RFCOMM_DATA_PACKET) {
        if (relay_fd >= 0) {
            if (channel == active_rfcomm) queue_app(packet, size);
            return;
        }
        printf("RFCOMM received %u bytes\n", size);
        for (uint16_t i = 0; i < size; i++) {
            matched = packet[i] == detect[matched] ? matched + 1 : packet[i] == detect[0];
            if (matched == sizeof(detect)) {
                puts("iAP2 detection response matched");
                exit(0);
            }
        }
        return;
    }
    if (type != HCI_EVENT_PACKET) return;
    switch (hci_event_packet_get_type(packet)) {
        case BTSTACK_EVENT_STATE:
            if (btstack_event_state_get_state(packet) == HCI_STATE_WORKING) {
                bd_addr_t actual_address;
                gap_local_bd_addr(actual_address);
                if (configure_address && memcmp(actual_address, local_address, sizeof(actual_address)) != 0) {
                    puts("Controller did not activate trial Bluetooth address");
                    exit(6);
                }
                puts(configure_address ? "Trial Bluetooth address verified; querying iPhone SDP"
                                       : "HCI ready, querying iPhone SDP");
                if (pairing_mode) {
                    puts("DiPlay Wireless is discoverable; waiting for the phone to initiate pairing");

                } else {
                    query_phone(NULL);
                }
            }
            break;
        case HCI_EVENT_CONNECTION_COMPLETE:
            printf("Bluetooth ACL status 0x%02x\n", hci_event_connection_complete_get_status(packet));
            break;
        case HCI_EVENT_USER_CONFIRMATION_REQUEST: {
            bd_addr_t address;
            hci_event_user_confirmation_request_get_bd_addr(packet, address);
            if (!pairing_mode || memcmp(phone, address, sizeof(address)) != 0) {
                puts("Pairing declined outside the selected device setup");
                gap_ssp_confirmation_negative(address);
                break;
            }
            printf("DiPlay Wireless pairing code %06u\n",
                   (unsigned int)hci_event_user_confirmation_request_get_numeric_value(packet));
            gap_ssp_confirmation_response(address);
            break;
        }
        case HCI_EVENT_SIMPLE_PAIRING_COMPLETE:
            printf("Bluetooth pairing completed with status 0x%02x\n",
                   hci_event_simple_pairing_complete_get_status(packet));
            break;
        case HCI_EVENT_LINK_KEY_NOTIFICATION: {
            bd_addr_t address;
            reverse_bd_addr(packet + 2, address);
            if (memcmp(phone, address, sizeof(address)) != 0) break;
            puts("Bluetooth bond stored");
            if (!active_rfcomm) {
                btstack_run_loop_remove_timer(&retry_timer);
                btstack_run_loop_set_timer(&retry_timer, 1500);
                btstack_run_loop_add_timer(&retry_timer);
            }
            break;
        }
        case SDP_EVENT_QUERY_RFCOMM_SERVICE:
            rfcomm_channel = sdp_event_query_rfcomm_service_get_rfcomm_channel(packet);
            printf("iAP2 SDP service found on RFCOMM channel %u\n", rfcomm_channel);
            break;
        case SDP_EVENT_QUERY_COMPLETE: {
            if (active_rfcomm) break;
            int status = sdp_event_query_complete_get_status(packet);
            printf("SDP finished with status 0x%02x\n", status);
            if (status || !rfcomm_channel) {
                if (!pairing_mode) exit(3);
                btstack_run_loop_set_timer(&retry_timer, 3000);
                btstack_run_loop_add_timer(&retry_timer);
                break;
            }
            status = rfcomm_create_channel(on_event, phone, rfcomm_channel, NULL);
            if (status) { printf("Could not start RFCOMM: 0x%02x\n", status); exit(4); }
            break;
        }
        case RFCOMM_EVENT_INCOMING_CONNECTION: {
            bd_addr_t address;
            rfcomm_event_incoming_connection_get_bd_addr(packet, address);
            uint16_t cid = rfcomm_event_incoming_connection_get_rfcomm_cid(packet);
            if (memcmp(phone, address, sizeof(address)) == 0 && !active_rfcomm) {
                puts("iPhone opened the advertised iAP2 channel");
                btstack_run_loop_remove_timer(&retry_timer);
                rfcomm_accept_connection(cid);
            } else {
                rfcomm_decline_connection(cid);
            }
            break;
        }
        case RFCOMM_EVENT_CHANNEL_OPENED: {
            int status = rfcomm_event_channel_opened_get_status(packet);
            printf("RFCOMM opened with status 0x%02x\n", status);
            if (active_rfcomm) {
                if (!status) rfcomm_disconnect(rfcomm_event_channel_opened_get_rfcomm_cid(packet));
                break;
            }
            if (status) {
                if (!pairing_mode) exit(4);
                btstack_run_loop_remove_timer(&retry_timer);
                btstack_run_loop_set_timer(&retry_timer, 4500);
                btstack_run_loop_add_timer(&retry_timer);
                break;
            }
            active_rfcomm = rfcomm_event_channel_opened_get_rfcomm_cid(packet);
            btstack_run_loop_remove_timer(&retry_timer);
            if (relay_fd >= 0) {
                relay_mtu = rfcomm_event_channel_opened_get_max_frame_size(packet);
                if (relay_mtu > sizeof(to_phone)) relay_mtu = sizeof(to_phone);
                if (!relay_mtu) relay_error("Bluetooth negotiated an invalid RFCOMM MTU");
                btstack_run_loop_set_data_source_fd(&relay_source, relay_fd);
                btstack_run_loop_set_data_source_handler(&relay_source, relay_io);
                btstack_run_loop_add_data_source(&relay_source);
                btstack_run_loop_enable_data_source_callbacks(&relay_source, DATA_SOURCE_CALLBACK_READ);
                const uint8_t ready = 'A';
                queue_app(&ready, 1);
                btstack_run_loop_remove_timer(&deadline);
                btstack_run_loop_set_timer(&deadline, 120000);
                btstack_run_loop_add_timer(&deadline);
                puts("DiPlay app connected to the real RFCOMM byte stream");
            } else {
                rfcomm_request_can_send_now_event(active_rfcomm);
            }
            break;
        }
        case RFCOMM_EVENT_CAN_SEND_NOW:
            if (relay_fd < 0) {
                rfcomm_send(rfcomm_event_can_send_now_get_rfcomm_cid(packet), detect, sizeof(detect));
            } else if (to_phone_used && rfcomm_event_can_send_now_get_rfcomm_cid(packet) == active_rfcomm) {
                if (rfcomm_send(active_rfcomm, to_phone, (uint16_t)to_phone_used) != 0) {
                    relay_error("Bluetooth could not write iAP2 bytes");
                }
                to_phone_used = 0;
                btstack_run_loop_enable_data_source_callbacks(&relay_source, DATA_SOURCE_CALLBACK_READ);
            }
            break;
        case RFCOMM_EVENT_CHANNEL_CLOSED:
            if (rfcomm_event_channel_closed_get_rfcomm_cid(packet) != active_rfcomm) break;
            puts("iPhone closed the RFCOMM channel");
            exit(relay_fd < 0 ? 4 : 0);
        default:
            break;
    }
}

int main(int argc, char **argv) {
    setvbuf(stdout, NULL, _IONBF, 0);
    if (argc < 2 || argc > 5 || !sscanf_bd_addr(argv[1], phone)) {
        fputs("Supply the iPhone Bluetooth address\n", stderr);
        return 1;
    }
    static const hci_transport_config_uart_t config = {
        HCI_TRANSPORT_CONFIG_UART, 0, 0, 0, "/dev/goc_stpbt", BTSTACK_UART_PARITY_OFF
    };
    btstack_memory_init();
    btstack_run_loop_init(btstack_run_loop_posix_get_instance());
    hci_init(hci_transport_h4_instance_for_uart(btstack_uart_posix_instance()), &config);
    if (argc >= 3) {
        if (!sscanf_bd_addr(argv[2], local_address) || (local_address[0] & 3) != 2) {
            fputs("A locally administered unicast address is required\n", stderr);
            return 1;
        }
        configure_address = 1;
        hci_set_chipset(&mediatek);
        hci_set_bd_addr(local_address);
    }
    pairing_mode = argc == 4 && strcmp(argv[3], "pair") == 0;
    umask(0077);
    if (argc == 5 && strcmp(argv[3], "relay") == 0) {
        char *end = NULL;
        unsigned long uid = strtoul(argv[4], &end, 10);
        if (*end || uid < 10000 || uid > 65535UL) return 1;
        pid_t supervisor = getppid();
        if (supervisor == 1 || prctl(PR_SET_PDEATHSIG, SIGTERM) < 0 || getppid() != supervisor) {
            relay_error("The iAP2 relay needs its Bluetooth lease supervisor");
        }
        relay_fd = authorized_client((uid_t)uid);
        acquire_radio();
        btstack_run_loop_set_timer_handler(&app_watch, check_app);
        check_app(&app_watch);
        gap_connectable_control(1);
    }
    gap_set_local_name(local_name);
    gap_set_class_of_device(0x200420);
    inquiry_response[0] = (uint8_t)sizeof(local_name);
    inquiry_response[1] = 0x09;
    memcpy(inquiry_response + 2, local_name, sizeof(local_name) - 1);
    const size_t service_offset = sizeof(local_name) + 1;
    inquiry_response[service_offset] = 17;
    inquiry_response[service_offset + 1] = 0x07;
    for (size_t i = 0; i < sizeof(accessory_uuid); i++) {
        inquiry_response[service_offset + 2 + i] = accessory_uuid[sizeof(accessory_uuid) - i - 1];
    }
    gap_set_extended_inquiry_response(inquiry_response);
    const btstack_tlv_t *tlv = btstack_tlv_posix_init_instance(&key_store, key_file);
    hci_set_link_key_db(btstack_link_key_db_tlv_get_instance(tlv, &key_store));
    gap_set_bondable_mode(pairing_mode);
    if (pairing_mode) {
        gap_connectable_control(1);
        gap_discoverable_control(1);
        gap_ssp_set_authentication_requirement(SSP_IO_AUTHREQ_MITM_PROTECTION_REQUIRED_GENERAL_BONDING);
    }
    gap_ssp_set_io_capability(SSP_IO_CAPABILITY_DISPLAY_YES_NO);
    gap_ssp_set_auto_accept(0);
    l2cap_init();
    rfcomm_init();
    sdp_init();
    rfcomm_register_service(on_event, 1, 990);
    spp_create_custom_sdp_record(service_record, sdp_create_service_record_handle(), accessory_uuid, 1, local_name);
    sdp_register_service(service_record);
    controller_events.callback = &on_event;
    hci_add_event_handler(&controller_events);
    btstack_run_loop_set_timer_handler(&deadline, &on_timeout);
    btstack_run_loop_set_timer_handler(&retry_timer, &query_phone);
    btstack_run_loop_set_timer(&deadline, pairing_mode ? 115000 : 18000);
    btstack_run_loop_add_timer(&deadline);
    puts("Opening SS-11 Bluetooth controller");
    hci_power_control(HCI_POWER_ON);
    btstack_run_loop_execute();
    return 1;
}
