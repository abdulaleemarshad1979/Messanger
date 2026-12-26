// ESP32-C3 glue only: pins, SPI, UART, NimBLE, NVS, USB console. All logic is in ../include (tested on a PC).
// RELAY_SCANNER: boards B and C, which only pass heard adverts to board A.
#include <cinttypes>
#include <cstdio>
#include <cstring>
#include "driver/gpio.h"
#include "driver/spi_master.h"
#include "driver/uart.h"
#include "driver/usb_serial_jtag.h"
#include "esp_attr.h"
#include "esp_mac.h"
#include "esp_partition.h"
#include "esp_random.h"
#include "esp_rom_sys.h"
#include "esp_system.h"
#include "esp_task_wdt.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"
#include "host/ble_hs.h"
#include "host/util/util.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "nvs.h"
#include "nvs_flash.h"
#include "link.h"
#ifndef RELAY_SCANNER
#include "node.h"
#endif

// Board A
constexpr gpio_num_t PIN_SCK = GPIO_NUM_4, PIN_MISO = GPIO_NUM_5, PIN_MOSI = GPIO_NUM_6, PIN_NSS = GPIO_NUM_7,
                     PIN_BUSY = GPIO_NUM_3, PIN_DIO1 = GPIO_NUM_10, PIN_RESET = GPIO_NUM_21, PIN_RXEN = GPIO_NUM_0;
constexpr int PIN_RX_B = 20, PIN_RX_C = 1;
// Boards B and C
constexpr int PIN_TX_SCAN = 4;
constexpr int BAUD = 460800;

static uint64_t ms() { return (uint64_t)esp_timer_get_time() / 1000; }

struct Heard { uint8_t len, data[fw::MAX_ITEM]; };
static StaticQueue_t queueMem;
static uint8_t queueBytes[32 * sizeof(Heard)];
static QueueHandle_t queue;
static uint8_t ownAddr;

// ---- scanning (NimBLE host task): service data 0xFFF0 goes into the queue
static int onScan(ble_gap_event* e, void*) {
    if (e->type != BLE_GAP_EVENT_EXT_DISC) return 0;
    static fw::AdvJoin join;
    static Heard h;
    const auto& d = e->ext_disc;
    const uint8_t *ad = nullptr, *item = nullptr;
    int n = join.feed(d.addr.val, d.sid, d.data_status, d.data, d.length_data, &ad);
    if (!n) return 0;
    int len = fw::serviceData(ad, n, &item);
    if (len < 1 || len > fw::MAX_ITEM) return 0;
    h.len = (uint8_t)len;
    memcpy(h.data, item, (size_t)len);
    xQueueSend(queue, &h, 0);                                 // full: dropped, the sender repeats
    return 0;
}
static void onSync() {
    ESP_ERROR_CHECK(ble_hs_util_ensure_addr(0));
    ESP_ERROR_CHECK(ble_hs_id_infer_auto(0, &ownAddr));
    ble_gap_ext_disc_params p = {};
    p.itvl = 160; p.window = 160;                             // 100 ms, all of it
    p.passive = 1;
    ESP_ERROR_CHECK(ble_gap_ext_disc(ownAddr, 0, 0, 0 /* keep duplicates */, 0, 0, &p, nullptr, onScan, nullptr));
}
static void hostTask(void*) {
    nimble_port_run();
    nimble_port_freertos_deinit();
}
static void startBle() {
    queue = xQueueCreateStatic(32, sizeof(Heard), queueBytes, &queueMem);
    ESP_ERROR_CHECK(nimble_port_init());
    ble_hs_cfg.sync_cb = onSync;
    ble_hs_cfg.reset_cb = [](int) { esp_restart(); };
    nimble_port_freertos_init(hostTask);
}
static void startUart(uart_port_t port, int tx, int rx) {
    uart_config_t c = {};
    c.baud_rate = BAUD;
    c.data_bits = UART_DATA_8_BITS;
    c.parity = UART_PARITY_DISABLE;
    c.stop_bits = UART_STOP_BITS_1;
    c.flow_ctrl = UART_HW_FLOWCTRL_DISABLE;
    c.source_clk = UART_SCLK_DEFAULT;
    ESP_ERROR_CHECK(uart_driver_install(port, 2048, 0, 0, nullptr, 0));
    ESP_ERROR_CHECK(uart_param_config(port, &c));
    ESP_ERROR_CHECK(uart_set_pin(port, tx, rx, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE));
}

#ifdef RELAY_SCANNER
extern "C" void app_main() {
    ESP_ERROR_CHECK(nvs_flash_init());                        // the Bluetooth controller needs it
    startUart(UART_NUM_1, PIN_TX_SCAN, UART_PIN_NO_CHANGE);
    startBle();
    ESP_ERROR_CHECK(esp_task_wdt_add(nullptr));
    static fw::Dedup dedup;
    static Heard h;
    static uint8_t out[fw::MAX_ITEM + 4];
    for (;;) {
        esp_task_wdt_reset();
        if (!xQueueReceive(queue, &h, pdMS_TO_TICKS(100)) || dedup.seen(h.data, h.len, ms())) continue;
        uart_write_bytes(UART_NUM_1, out, (size_t)fw::uartEncode(h.data, h.len, out));
    }
}
#else

struct EspSpi : fw::Spi {
    spi_device_handle_t dev = nullptr;
    void init() {
        gpio_config_t out = {};
        out.pin_bit_mask = 1ULL << PIN_NSS | 1ULL << PIN_RESET;
#ifdef RELAY_WAVESHARE
        out.pin_bit_mask |= 1ULL << PIN_RXEN;
#endif
        out.mode = GPIO_MODE_OUTPUT;
        gpio_reset_pin(PIN_NSS); gpio_reset_pin(PIN_RESET);   // GPIO21 starts as the ROM's UART TX
        ESP_ERROR_CHECK(gpio_config(&out));
        gpio_set_level(PIN_NSS, 1); gpio_set_level(PIN_RESET, 1);
        gpio_config_t in = {};
        in.pin_bit_mask = 1ULL << PIN_BUSY | 1ULL << PIN_DIO1;
        in.mode = GPIO_MODE_INPUT;
        in.pull_down_en = GPIO_PULLDOWN_ENABLE;
        ESP_ERROR_CHECK(gpio_config(&in));
        spi_bus_config_t bus = {};
        bus.sclk_io_num = PIN_SCK; bus.miso_io_num = PIN_MISO; bus.mosi_io_num = PIN_MOSI;
        bus.quadwp_io_num = -1; bus.quadhd_io_num = -1;
        ESP_ERROR_CHECK(spi_bus_initialize(SPI2_HOST, &bus, SPI_DMA_DISABLED));   // no DMA: no hidden allocation
        spi_device_interface_config_t d = {};
        d.clock_speed_hz = 8000000;
        d.spics_io_num = -1;                                  // NSS by hand, across 64-byte pieces
        d.queue_size = 1;
        ESP_ERROR_CHECK(spi_bus_add_device(SPI2_HOST, &d, &dev));
    }
    void transfer(const uint8_t* tx, uint8_t* rx, int n) override {
        gpio_set_level(PIN_NSS, 0);
        for (int at = 0; at < n; at += 64) {
            int k = n - at < 64 ? n - at : 64;
            spi_transaction_t t = {};
            t.length = (size_t)k * 8;
            t.tx_buffer = tx + at;
            t.rx_buffer = rx ? rx + at : nullptr;
            ESP_ERROR_CHECK(spi_device_polling_transmit(dev, &t));
        }
        gpio_set_level(PIN_NSS, 1);
    }
    bool busyPin() override { return gpio_get_level(PIN_BUSY); }
    void delayUs(int us) override { esp_rom_delay_us((uint32_t)us); }
    void reset() override {
        gpio_set_level(PIN_RESET, 0); esp_rom_delay_us(200);
        gpio_set_level(PIN_RESET, 1); esp_rom_delay_us(5000);
    }
    void rxen(bool on) override {
#ifdef RELAY_WAVESHARE
        gpio_set_level(PIN_RXEN, on);
#else
        (void)on;                                             // ISC: RXEN is driven inside the module, leave it open
#endif
    }
};

struct EspFlash : fw::Flash {
    const esp_partition_t* p = nullptr;
    int open(const char* name) {
        p = esp_partition_find_first(ESP_PARTITION_TYPE_DATA, ESP_PARTITION_SUBTYPE_ANY, name);
        return p ? (int)(p->size / 4096) : 0;
    }
    bool read(uint32_t at, void* b, int n) override { return esp_partition_read(p, at, b, (size_t)n) == ESP_OK; }
    bool write(uint32_t at, const void* b, int n) override { return esp_partition_write(p, at, b, (size_t)n) == ESP_OK; }
    bool erase(uint32_t at) override { return esp_partition_erase_range(p, at, 4096) == ESP_OK; }
};

static TaskHandle_t relayTask;
static void IRAM_ATTR onDio1(void*) {
    BaseType_t woken = pdFALSE;
    vTaskNotifyGiveFromISR(relayTask, &woken);
    portYIELD_FROM_ISR(woken);
}

// ---- adverts on air: each for 600 ms (6 events), one per advertising set
constexpr int SETS = CONFIG_BT_NIMBLE_MAX_EXT_ADV_INSTANCES;
static struct { fw::AdvQueue::Item* item; uint64_t until; } onAir[SETS];

static bool startAdvert(int i, const uint8_t* b, int n) {
    uint8_t ad[fw::MAX_ITEM + 4] = {(uint8_t)(n + 3), 0x16, 0xF0, 0xFF};
    memcpy(ad + 4, b, (size_t)n);
    ble_gap_ext_adv_params p = {};
    p.legacy_pdu = n + 4 <= 31;                               // short items reach phones without extended scanning
    p.itvl_min = 160; p.itvl_max = 176;
    p.own_addr_type = ownAddr;
    p.primary_phy = BLE_HCI_LE_PHY_1M;
    p.secondary_phy = BLE_HCI_LE_PHY_1M;
    p.tx_power = 127;                                         // no preference
    p.sid = (uint8_t)i;
    if (ble_gap_ext_adv_configure((uint8_t)i, &p, nullptr, nullptr, nullptr)) return false;
    os_mbuf* m = os_msys_get_pkthdr((uint16_t)(n + 4), 0);
    if (!m) return false;
    if (os_mbuf_append(m, ad, (uint16_t)(n + 4))) { os_mbuf_free_chain(m); return false; }
    if (ble_gap_ext_adv_set_data((uint8_t)i, m)) return false;    // takes the mbuf
    return ble_gap_ext_adv_start((uint8_t)i, 0, 0) == 0;
}
static void advertise(fw::AdvQueue& q, uint64_t t) {
    if (!ble_hs_synced()) return;
    for (int i = 0; i < SETS; i++) {
        auto& a = onAir[i];
        if (a.item) {
            if (t < a.until) continue;
            ble_gap_ext_adv_stop((uint8_t)i);
            a.item->state = fw::AdvQueue::DONE;
            a.item = nullptr;
        }
        fw::AdvQueue::Item* it = q.take();
        if (!it) continue;
        if (startAdvert(i, it->data, it->len)) a = {it, t + 600};
        else it->state = fw::AdvQueue::DONE;                  // the core sends it again
    }
}

static void save(const fw::Settings& s) {
    nvs_handle_t h;
    ESP_ERROR_CHECK(nvs_open("relay", NVS_READWRITE, &h));
    ESP_ERROR_CHECK(nvs_set_blob(h, "cfg", &s, sizeof s));
    ESP_ERROR_CHECK(nvs_commit(h));
    nvs_close(h);
}
static void saveTime(uint32_t unix) {
    nvs_handle_t h;
    if (nvs_open("relay", NVS_READWRITE, &h) != ESP_OK) return;
    nvs_set_u32(h, "time", unix);
    nvs_commit(h);
    nvs_close(h);
}

static void status(const fw::Node& n, const fw::Sx1262& r, const fw::Journal& sos, const fw::Journal& text) {
    uint64_t t = ms();
    printf("id %d  key %s  duty %.2f %%  power %d dBm\n", n.cfg.id, n.cfg.hasKey ? "set" : "NOT SET",
           n.cfg.duty / 100.0, n.cfg.power);
    if (n.clock.set) printf("clock %" PRIu32 "\n", n.clock.now(t));
    else printf("clock NOT SET (needs an admin phone, another relay, or: time <unix>)\n");
    printf("radio %s  errors 0x%04x  faults %" PRIu32 "  crc %" PRIu32 "\n", r.ok ? "ok" : "FAULT", r.errors, r.faults,
           r.crcBad);
    printf("stored sos %d text %d  replayed %" PRIu32 "  adverts dropped %" PRIu32 "  flash errors %" PRIu32 "\n",
           sos.liveCount(), text.liveCount(), n.replayed, n.adverts.dropped, sos.failed + text.failed);
    if (n.core) {
        const auto& s = n.core->stats;
        printf("queued sos %d text %d  airtime left %d ms  bad %" PRIu32 " stale %" PRIu32 " refused %" PRIu32
               " forwarded %" PRIu32 "\n", n.core->queued(relay::SOS), n.core->queued(relay::TEXT),
               (int)(n.core->tokensUs() / 1000), s.bad, s.stale, s.refused, s.forwarded);
    }
    printf("free heap %" PRIu32 "  uptime %" PRIu32 " s\n", esp_get_free_heap_size(), (uint32_t)(t / 1000));
}

static EspSpi spi;
static EspFlash sosFlash, textFlash;
alignas(relay::Relay) static uint8_t coreMem[sizeof(relay::Relay)];

extern "C" void app_main() {
    esp_err_t err = nvs_flash_init();
    if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        err = nvs_flash_init();
    }
    ESP_ERROR_CHECK(err);
    static fw::Settings cfg;
    uint32_t floor = 0;
    nvs_handle_t h;
    if (nvs_open("relay", NVS_READONLY, &h) == ESP_OK) {
        size_t n = sizeof cfg;
        if (nvs_get_blob(h, "cfg", &cfg, &n) != ESP_OK || n != sizeof cfg) cfg = fw::Settings{};
        nvs_get_u32(h, "time", &floor);
        nvs_close(h);
    }

    usb_serial_jtag_driver_config_t usb = {};
    usb.tx_buffer_size = 256;
    usb.rx_buffer_size = 256;
    ESP_ERROR_CHECK(usb_serial_jtag_driver_install(&usb));

    startUart(UART_NUM_0, UART_PIN_NO_CHANGE, PIN_RX_B);
    startUart(UART_NUM_1, UART_PIN_NO_CHANGE, PIN_RX_C);
    spi.init();                                               // after the UARTs: GPIO21 was U0TXD

    fw::RadioSetup rs;
#ifdef RELAY_WAVESHARE
    rs.tcxo = true;
#endif
    static fw::Sx1262 radio(spi, rs);
    radio.init();
    static int sosSectors = sosFlash.open("jsos"), textSectors = textFlash.open("jtxt");
    if (!sosSectors || !textSectors) abort();                 // wrong partition table
    static fw::Journal sos(sosFlash, sosSectors), text(textFlash, textSectors);
    static fw::Node node(radio, sos, text, cfg);
    node.clock.floor = floor;

    startBle();                                               // first: the random seed is better with the radio on
    node.start(coreMem, esp_random());
    printf("relay %d, core %u bytes, free heap %" PRIu32 "\n", cfg.id, (unsigned)sizeof(relay::Relay),
           esp_get_free_heap_size());
    if (!cfg.ready()) printf("not sending: set id and key\n");

    relayTask = xTaskGetCurrentTaskHandle();
    ESP_ERROR_CHECK(gpio_set_intr_type(PIN_DIO1, GPIO_INTR_POSEDGE));
    ESP_ERROR_CHECK(gpio_install_isr_service(0));
    ESP_ERROR_CHECK(gpio_isr_handler_add(PIN_DIO1, onDio1, nullptr));
    ESP_ERROR_CHECK(esp_task_wdt_add(nullptr));

    static Heard h2;
    static fw::UartRx rx[2];
    static char line[96];
    int len = 0;
    uint64_t saveAt = 60000;
    for (;;) {
        esp_task_wdt_reset();
        ulTaskNotifyTake(pdTRUE, 1);                          // one tick (1 ms) or DIO1
        for (int k = 0; k < 8 && xQueueReceive(queue, &h2, 0); k++) node.advert(h2.data, h2.len, ms());
        for (int p = 0; p < 2; p++) {
            uint8_t b[64];
            int n = uart_read_bytes(p ? UART_NUM_1 : UART_NUM_0, b, sizeof b, 0);
            for (int i = 0; i < n; i++)
                if (int m = rx[p].feed(b[i])) node.advert(rx[p].buf + 1, m, ms());
        }
        node.tick(ms());
        advertise(node.adverts, ms());

        uint8_t c;
        while (usb_serial_jtag_read_bytes(&c, 1, 0) == 1) {
            if (c != '\r' && c != '\n') {
                if (len < (int)sizeof line) line[len++] = (char)c;
                continue;
            }
            if (len == 0) continue;
            bool fits = len < (int)sizeof line;
            line[fits ? len : 0] = 0;
            len = 0;
            fw::Settings next = node.cfg;
            uint32_t when = 0;
            switch (fits ? fw::command(line, next, when) : fw::Cmd::BAD) {
                case fw::Cmd::SAVE_REBOOT: save(next); printf("saved, restarting\n"); vTaskDelay(100); esp_restart();
                case fw::Cmd::POWER: node.cfg = next; save(next); printf("ok\n"); break;
                case fw::Cmd::TIME:
                    node.setTime(when, ms());
                    if (node.clock.set) saveTime(node.clock.now(ms()));
                    printf(node.clock.set ? "ok\n" : "time out of range\n");
                    break;
                case fw::Cmd::STATUS: status(node, radio, sos, text); break;
                case fw::Cmd::NONE: break;
                default: printf("commands: id 1..10 | key <64 hex> | duty 0.1..10 | power -9..14 | time <unix> | status\n");
            }
            memset(line, 0, sizeof line);                     // may have held the key
            memset(&next, 0, sizeof next);
        }
        if (node.clock.set && ms() >= saveAt) {
            saveAt = ms() + 3600000;
            saveTime(node.clock.now(ms()));
        }
    }
}
#endif
