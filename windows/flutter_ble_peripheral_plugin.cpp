#include "flutter_ble_peripheral_plugin.h"

// This must be included before many other Windows headers.
#include <windows.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Storage.Streams.h>
#include <winrt/Windows.Devices.Radios.h>
#include <winrt/Windows.Devices.Bluetooth.h>
#include <winrt/Windows.Devices.Bluetooth.Advertisement.h>
#include <winrt/Windows.Devices.Bluetooth.GenericAttributeProfile.h>
#include <winrt/Windows.Devices.Enumeration.h>

#include <flutter/method_channel.h>
#include <flutter/basic_message_channel.h>
#include <flutter/event_channel.h>
#include <flutter/event_stream_handler_functions.h>
#include <flutter/plugin_registrar_windows.h>
#include <flutter/standard_method_codec.h>
#include <flutter/standard_message_codec.h>

#include <algorithm>
#include <array>
#include <cstdio>
#include <chrono>
#include <map>
#include <memory>
#include <optional>
#include <stdexcept>
#include <string>
#include <vector>

// For getPlatformVersion; remove unless needed for your plugin implementation.
#include <VersionHelpers.h>
#include <shellapi.h>

#pragma warning( push )
#pragma warning( disable : 4101)
#pragma warning( disable : 4244)

namespace flutter_ble_peripheral {

    // static
    void FlutterBlePeripheralPlugin::RegisterWithRegistrar(
        flutter::PluginRegistrarWindows* registrar) {
        auto channel =
            std::make_unique<flutter::MethodChannel<flutter::EncodableValue>>(
                registrar->messenger(), "dev.steenbakker.flutter_ble_peripheral/ble_state",
                &flutter::StandardMethodCodec::GetInstance());

        auto event_state_changed =
            std::make_unique<flutter::EventChannel<flutter::EncodableValue>>(
                registrar->messenger(), "dev.steenbakker.flutter_ble_peripheral/ble_state_changed",
                &flutter::StandardMethodCodec::GetInstance());

        auto plugin = std::make_unique<FlutterBlePeripheralPlugin>();

        channel->SetMethodCallHandler(
            [plugin_pointer = plugin.get()](const auto& call, auto result) {
                plugin_pointer->HandleMethodCall(call, std::move(result));
            });

        auto state_handler = std::make_unique<
            flutter::StreamHandlerFunctions<>>(
                [plugin_pointer = plugin.get()](
                    const flutter::EncodableValue* arguments,
                    std::unique_ptr<flutter::EventSink<>>&& events)
                -> std::unique_ptr<flutter::StreamHandlerError<>> {
                    plugin_pointer->state_changed_sink_ = std::move(events);
                    plugin_pointer->SendCurrentState();
                    return nullptr;
                },
                [plugin_pointer = plugin.get()](const flutter::EncodableValue* arguments)
                    -> std::unique_ptr<flutter::StreamHandlerError<>> {
                    plugin_pointer->state_changed_sink_ = nullptr;
                    return nullptr;
                });
        event_state_changed->SetStreamHandler(std::move(state_handler));

        auto event_data_received =
            std::make_unique<flutter::EventChannel<flutter::EncodableValue>>(
                registrar->messenger(),
                "dev.steenbakker.flutter_ble_peripheral/ble_data_received",
                &flutter::StandardMethodCodec::GetInstance());
        event_data_received->SetStreamHandler(
            std::make_unique<flutter::StreamHandlerFunctions<>>(
                [plugin_pointer = plugin.get()](
                    const flutter::EncodableValue*,
                    std::unique_ptr<flutter::EventSink<>>&& events)
                -> std::unique_ptr<flutter::StreamHandlerError<>> {
                    plugin_pointer->data_received_sink_ = std::move(events);
                    return nullptr;
                },
                [plugin_pointer = plugin.get()](const flutter::EncodableValue*)
                    -> std::unique_ptr<flutter::StreamHandlerError<>> {
                    plugin_pointer->data_received_sink_ = nullptr;
                    return nullptr;
                }));

        auto event_mtu_changed =
            std::make_unique<flutter::EventChannel<flutter::EncodableValue>>(
                registrar->messenger(),
                "dev.steenbakker.flutter_ble_peripheral/ble_mtu_changed",
                &flutter::StandardMethodCodec::GetInstance());
        event_mtu_changed->SetStreamHandler(
            std::make_unique<flutter::StreamHandlerFunctions<>>(
                [plugin_pointer = plugin.get()](
                    const flutter::EncodableValue*,
                    std::unique_ptr<flutter::EventSink<>>&& events)
                -> std::unique_ptr<flutter::StreamHandlerError<>> {
                    plugin_pointer->mtu_changed_sink_ = std::move(events);
                    return nullptr;
                },
                [plugin_pointer = plugin.get()](const flutter::EncodableValue*)
                    -> std::unique_ptr<flutter::StreamHandlerError<>> {
                    plugin_pointer->mtu_changed_sink_ = nullptr;
                    return nullptr;
                }));

        auto event_subscription =
            std::make_unique<flutter::EventChannel<flutter::EncodableValue>>(
                registrar->messenger(),
                "dev.steenbakker.flutter_ble_peripheral/ble_subscription_changed",
                &flutter::StandardMethodCodec::GetInstance());
        event_subscription->SetStreamHandler(
            std::make_unique<flutter::StreamHandlerFunctions<>>(
                [plugin_pointer = plugin.get()](
                    const flutter::EncodableValue*,
                    std::unique_ptr<flutter::EventSink<>>&& events)
                -> std::unique_ptr<flutter::StreamHandlerError<>> {
                    plugin_pointer->subscription_sink_ = std::move(events);
                    plugin_pointer->SendCurrentSubscriptions();
                    return nullptr;
                },
                [plugin_pointer = plugin.get()](const flutter::EncodableValue*)
                    -> std::unique_ptr<flutter::StreamHandlerError<>> {
                    plugin_pointer->subscription_sink_ = nullptr;
                    return nullptr;
                }));

        registrar->AddPlugin(std::move(plugin));
    }

    FlutterBlePeripheralPlugin::FlutterBlePeripheralPlugin()
        : ui_thread_(winrt::apartment_context()) {
        InitializeAsync();
    }

    FlutterBlePeripheralPlugin::~FlutterBlePeripheralPlugin() {
        // Revoke before the members go away: a radio or publisher event firing
        // afterwards would run against a destroyed plugin.
        *alive_ = false;
        try {
            if (bluetoothRadio && radioStateChangedToken) {
                bluetoothRadio.StateChanged(radioStateChangedToken);
            }
            if (bluetoothLEPublisher) {
                if (bluetoothLEPublisherStatusChangedToken) {
                    bluetoothLEPublisher.StatusChanged(bluetoothLEPublisherStatusChangedToken);
                }
                if (bluetoothLEPublisher.Status() == BluetoothLEAdvertisementPublisherStatus::Started) {
                    bluetoothLEPublisher.Stop();
                }
            }
            // Same reason: a read, write or subscription event arriving after
            // this would run against a destroyed plugin.
            StopGattServer();
        }
        catch (...) {
            // Nothing useful to do while tearing down.
        }
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::InitializeAsync() {
        auto alive = alive_;
        auto ui_thread = ui_thread_;
        // Found into a local and only stored on the UI thread, since a lookup
        // run again later races the method handler reading the radio.
        Radio found{ nullptr };
        try {
            auto bluetoothAdapter = co_await BluetoothAdapter::GetDefaultAsync();
            if (bluetoothAdapter) {
                found = co_await bluetoothAdapter.GetRadioAsync();
            } else {
                // Adapter unreachable via default path (e.g. disabled in Device Manager).
                // Enumerate radios directly so we can distinguish disabled from unsupported.
                auto radios = co_await Radio::GetRadiosAsync();
                for (auto const& radio : radios) {
                    if (radio.Kind() == RadioKind::Bluetooth) {
                        found = radio;
                        break;
                    }
                }
            }
        }
        catch (...) {
            found = nullptr;
        }

        // Until this has run there is no radio to report on, so a listener that
        // attached in the meantime is still sitting on unknown, and a start() is
        // still waiting on a radio that had not been found yet.
        try {
            co_await ui_thread;
            if (!*alive) co_return;
            if (found && !bluetoothRadio) {
                bluetoothRadio = found;
                radioStateChangedToken = bluetoothRadio.StateChanged({ this, &FlutterBlePeripheralPlugin::OnRadioStateChanged });
            }
            if (!StartPendingAdvertisement()) {
                PublishState(CurrentState());
            }

            radio_looked_up_ = true;
            auto waiting = std::move(waiting_on_radio_);
            waiting_on_radio_.clear();
            // One that throws must not leave the calls queued behind it
            // unanswered.
            for (auto& work : waiting) {
                try {
                    work();
                }
                catch (...) {
                }
            }
        }
        catch (...) {
            // An exception leaving here would take the process with it, and there
            // is nothing left to report to anyway.
        }
    }

    void FlutterBlePeripheralPlugin::LookUpMissingRadio() {
        // An adapter that turns up after launch, a dongle plugged in later or a
        // driver slow at boot, is only found by looking again. The Radio object
        // itself survives Bluetooth being turned off and on.
        if (radio_looked_up_ && !bluetoothRadio) {
            radio_looked_up_ = false;
            InitializeAsync();
        }
    }

    void FlutterBlePeripheralPlugin::WhenRadioReady(std::function<void()> work) {
        LookUpMissingRadio();
        if (radio_looked_up_) {
            work();
            return;
        }
        waiting_on_radio_.push_back(std::move(work));
    }


    // The tail of the Bluetooth Base UUID, onto which the 16 and 32 bit short
    // forms of a service uuid are expanded.
    constexpr auto kBluetoothBaseSuffix = "00001000800000805F9B34FB";

    // Advertising data types for service data, per the Bluetooth Core Supplement:
    // a 16, 32 and 128 bit service uuid respectively.
    constexpr uint8_t kServiceData16Bit = 0x16;
    constexpr uint8_t kServiceData32Bit = 0x20;
    constexpr uint8_t kServiceData128Bit = 0x21;

    // Where Settings keeps the connected devices switches. Share across devices
    // and Nearby sharing each make Windows broadcast a beacon of its own, which
    // on an adapter with a single advertising set takes turns with the app's
    // advertisement: about one second of every six goes to the app.
    constexpr auto kCdpKey = L"Software\\Microsoft\\Windows\\CurrentVersion\\CDP";
    constexpr auto kShareAcrossDevicesValue = L"RomeSdkChannelUserAuthzPolicy";
    constexpr auto kNearbyShareValue = L"NearShareChannelUserAuthzPolicy";

    // A service uuid, with the width it was written in, which decides how a
    // service data section encodes it.
    struct ServiceUuid {
        winrt::guid guid;
        size_t bits;
    };

    // std::invalid_argument keeps only the pointer it is handed, so a message
    // built at run time is dangling by the time it is caught. This owns it.
    class InvalidArgument : public std::exception {
    public:
        explicit InvalidArgument(std::string message) : message_(std::move(message)) {}
        const char* what() const noexcept override { return message_.c_str(); }

    private:
        std::string message_;
    };

    uint8_t ParseHexDigit(char digit, const std::string& uuid) {
        if (digit >= '0' && digit <= '9') return static_cast<uint8_t>(digit - '0');
        if (digit >= 'a' && digit <= 'f') return static_cast<uint8_t>(digit - 'a' + 10);
        if (digit >= 'A' && digit <= 'F') return static_cast<uint8_t>(digit - 'A' + 10);
        throw InvalidArgument("Invalid service uuid: " + uuid);
    }

    // Accepts the 16 bit ("A1B2"), 32 bit ("A1B2C3D4") and 128 bit forms, like the
    // Android and Apple implementations do, expanding the short forms onto the
    // Bluetooth Base UUID.
    ServiceUuid ParseServiceUuid(const std::string& value) {
        std::string hex;
        for (char character : value) {
            if (character != '-') hex.push_back(character);
        }

        size_t bits;
        switch (hex.size()) {
            case 4: bits = 16; hex = "0000" + hex + kBluetoothBaseSuffix; break;
            case 8: bits = 32; hex = hex + kBluetoothBaseSuffix; break;
            case 32: bits = 128; break;
            default: throw InvalidArgument("Invalid service uuid: " + value);
        }

        std::array<uint8_t, 16> bytes{};
        for (size_t i = 0; i < bytes.size(); i++) {
            bytes[i] = static_cast<uint8_t>(
                (ParseHexDigit(hex[i * 2], value) << 4) | ParseHexDigit(hex[i * 2 + 1], value));
        }

        return ServiceUuid{
            winrt::guid{
                (static_cast<uint32_t>(bytes[0]) << 24) | (static_cast<uint32_t>(bytes[1]) << 16) |
                    (static_cast<uint32_t>(bytes[2]) << 8) | static_cast<uint32_t>(bytes[3]),
                static_cast<uint16_t>((static_cast<uint16_t>(bytes[4]) << 8) | bytes[5]),
                static_cast<uint16_t>((static_cast<uint16_t>(bytes[6]) << 8) | bytes[7]),
                { bytes[8], bytes[9], bytes[10], bytes[11],
                  bytes[12], bytes[13], bytes[14], bytes[15] },
            },
            bits,
        };
    }

    // The canonical lowercase 128 bit form, which is what Dart is told a write
    // or a subscription landed on. Android and Apple report the same spelling.
    std::string FormatUuid(const winrt::guid& uuid) {
        char text[37];
        snprintf(
            text, sizeof(text),
            "%08x-%04x-%04x-%02x%02x-%02x%02x%02x%02x%02x%02x",
            uuid.Data1, uuid.Data2, uuid.Data3,
            uuid.Data4[0], uuid.Data4[1], uuid.Data4[2], uuid.Data4[3],
            uuid.Data4[4], uuid.Data4[5], uuid.Data4[6], uuid.Data4[7]);
        return std::string(text);
    }

    // The little endian uuid a service data section carries ahead of the data,
    // along with the advertising data type matching its width.
    std::vector<uint8_t> ServiceDataPrefix(const ServiceUuid& uuid, uint8_t& data_type) {
        const auto& guid = uuid.guid;
        switch (uuid.bits) {
            case 16:
                data_type = kServiceData16Bit;
                return {
                    static_cast<uint8_t>(guid.Data1),
                    static_cast<uint8_t>(guid.Data1 >> 8),
                };
            case 32:
                data_type = kServiceData32Bit;
                return {
                    static_cast<uint8_t>(guid.Data1),
                    static_cast<uint8_t>(guid.Data1 >> 8),
                    static_cast<uint8_t>(guid.Data1 >> 16),
                    static_cast<uint8_t>(guid.Data1 >> 24),
                };
            default:
                data_type = kServiceData128Bit;
                return {
                    guid.Data4[7], guid.Data4[6], guid.Data4[5], guid.Data4[4],
                    guid.Data4[3], guid.Data4[2], guid.Data4[1], guid.Data4[0],
                    static_cast<uint8_t>(guid.Data3),
                    static_cast<uint8_t>(guid.Data3 >> 8),
                    static_cast<uint8_t>(guid.Data2),
                    static_cast<uint8_t>(guid.Data2 >> 8),
                    static_cast<uint8_t>(guid.Data1),
                    static_cast<uint8_t>(guid.Data1 >> 8),
                    static_cast<uint8_t>(guid.Data1 >> 16),
                    static_cast<uint8_t>(guid.Data1 >> 24),
                };
        }
    }

    // The standard method codec only keeps a typed byte vector for a `Uint8List`;
    // a `List<int>` arrives as a list of boxed ints, so both have to be accepted.
    std::optional<std::vector<uint8_t>> ReadBytes(const EncodableMap& arguments, const char* key) {
        auto it = arguments.find(EncodableValue(key));
        if (it == arguments.end() || std::holds_alternative<std::monostate>(it->second)) {
            return std::nullopt;
        }
        if (const auto* bytes = std::get_if<std::vector<uint8_t>>(&it->second)) {
            return *bytes;
        }
        if (const auto* list = std::get_if<flutter::EncodableList>(&it->second)) {
            std::vector<uint8_t> bytes;
            bytes.reserve(list->size());
            for (const auto& value : *list) {
                const auto* number = std::get_if<std::int32_t>(&value);
                if (!number) {
                    throw InvalidArgument(std::string("Expected a byte payload for ") + key);
                }
                bytes.push_back(static_cast<uint8_t>(*number));
            }
            return bytes;
        }
        throw InvalidArgument(std::string("Expected a byte payload for ") + key);
    }

    // The byte payload under `key`, without the int-list conversion ReadBytes
    // does, so that a large sendData payload is not copied twice.
    const std::vector<uint8_t>* ReadRawBytes(const EncodableMap& arguments, const char* key) {
        auto it = arguments.find(EncodableValue(key));
        if (it == arguments.end()) return nullptr;
        return std::get_if<std::vector<uint8_t>>(&it->second);
    }

    std::optional<std::string> ReadString(const EncodableMap& arguments, const char* key) {
        auto it = arguments.find(EncodableValue(key));
        if (it == arguments.end()) return std::nullopt;
        if (const auto* value = std::get_if<std::string>(&it->second)) return *value;
        return std::nullopt;
    }

    std::optional<bool> ReadBool(const EncodableMap& arguments, const char* key) {
        auto it = arguments.find(EncodableValue(key));
        if (it == arguments.end()) return std::nullopt;
        if (const auto* value = std::get_if<bool>(&it->second)) return *value;
        return std::nullopt;
    }

    std::optional<std::int64_t> ReadInt(const EncodableMap& arguments, const char* key) {
        auto it = arguments.find(EncodableValue(key));
        if (it == arguments.end()) return std::nullopt;
        if (const auto* value = std::get_if<std::int32_t>(&it->second)) return *value;
        if (const auto* value = std::get_if<std::int64_t>(&it->second)) return *value;
        return std::nullopt;
    }

    // `includeDeviceName` is ignored: a Windows publisher has no way to pull in the
    // system Bluetooth name, so a name has to be given as `localName`.
    // Builds the payload out of the fields a Windows publisher will carry.
    //
    // That is manufacturer data and service data, and nothing else: the publisher
    // refuses to start at all on a legacy advertisement that sets a local name or
    // service uuids, whether through the properties or as data sections of their
    // own. Both are still validated, so that a malformed uuid is reported the way
    // Android and Apple report it, but neither reaches the air.
    FlutterBlePeripheralPlugin::AdvertisementRequest
        FlutterBlePeripheralPlugin::ParseAdvertisement(
            const EncodableMap& arguments, bool serving_gatt) {
        AdvertisementRequest request;

        // How long to advertise for, from WindowsAdvertiseSettings. Zero leaves
        // the advertisement up, matching what Android does with its own timeout.
        // Unlike Android this applies on the extended path too, since a Windows
        // publisher has no per-set duration to end it instead.
        auto timeout = ReadInt(arguments, "windowstimeout").value_or(0);
        request.timeout = std::chrono::milliseconds(std::max<std::int64_t>(timeout, 0));

        // `manufacturerDataBytes` is the same payload as `manufacturerData`, sent as
        // a byte buffer rather than a list of ints.
        request.manufacturer_data = ReadBytes(arguments, "manufacturerDataBytes");
        if (!request.manufacturer_data) {
            request.manufacturer_data = ReadBytes(arguments, "manufacturerData");
        }
        if (request.manufacturer_data) {
            auto manufacturerId = ReadInt(arguments, "manufacturerId");
            if (!manufacturerId) {
                throw InvalidArgument("manufacturerData needs a manufacturerId");
            }
            request.manufacturer_id = static_cast<uint16_t>(*manufacturerId);
        }

        // When the plural `serviceUuids` is set the singular `serviceUuid` is not
        // used, matching the Android and Apple implementations.
        std::vector<std::string> serviceUuids;
        auto uuidsIt = arguments.find(EncodableValue("serviceUuids"));
        if (uuidsIt != arguments.end()) {
            if (const auto* list = std::get_if<flutter::EncodableList>(&uuidsIt->second)) {
                for (const auto& value : *list) {
                    const auto* uuid = std::get_if<std::string>(&value);
                    if (!uuid) {
                        throw InvalidArgument("Invalid service uuid");
                    }
                    serviceUuids.push_back(*uuid);
                }
            }
        }
        if (serviceUuids.empty()) {
            if (auto uuid = ReadString(arguments, "serviceUuid")) {
                serviceUuids.push_back(*uuid);
            }
        }
        for (const auto& uuid : serviceUuids) {
            ParseServiceUuid(uuid);
        }

        if (auto serviceData = ReadBytes(arguments, "serviceData")) {
            auto serviceDataUuid = ReadString(arguments, "serviceDataUuid");
            if (!serviceDataUuid) {
                throw InvalidArgument("serviceData needs a serviceDataUuid");
            }

            auto& section = request.service_data.emplace(ServiceDataPrefix(
                ParseServiceUuid(*serviceDataUuid), request.service_data_type));
            section.insert(section.end(), serviceData->begin(), serviceData->end());
        }

        // The publisher fails to start on an empty payload, with an error that says
        // nothing about why. A GATT service advertises itself, so with one there is
        // still something on air and the publisher is simply left alone.
        if (!request.HasPayload() && !serving_gatt) {
            throw InvalidArgument(
                "Windows can only advertise manufacturerData and serviceData, "
                "one of which has to be set");
        }
        return request;
    }

    void FlutterBlePeripheralPlugin::ApplyAdvertisement(
        const AdvertisementRequest& request, const EncodableMap& arguments) {
        // Rebuild from scratch, so repeated calls do not stack up.
        auto advertisement = bluetoothLEPublisher.Advertisement();
        advertisement.ManufacturerData().Clear();
        advertisement.DataSections().Clear();
        advertise_timeout_ = request.timeout;

        if (request.manufacturer_data) {
            auto manufacturerData = Advertisement::BluetoothLEManufacturerData();
            manufacturerData.CompanyId(request.manufacturer_id);
            auto dataWriter = DataWriter();
            dataWriter.WriteBytes(*request.manufacturer_data);
            manufacturerData.Data(dataWriter.DetachBuffer());
            advertisement.ManufacturerData().Append(manufacturerData);
        }
        if (request.service_data) {
            auto dataWriter = DataWriter();
            dataWriter.WriteBytes(*request.service_data);
            advertisement.DataSections().Append(BluetoothLEAdvertisementDataSection(
                request.service_data_type, dataWriter.DetachBuffer()));
        }

        ApplyWindowsSettings(arguments);
    }

    // The WindowsAdvertiseSettings fields, which sit on the publisher rather than
    // on the advertisement. Each is a no-op on a build of Windows that predates
    // it, and the calls throw there rather than returning a status, so a failure
    // is swallowed instead of taking the whole advertisement down with it.
    //
    // The publisher is reused from one start to the next, so every field is set
    // each time, back to its default when it was not given; otherwise a setting
    // from an earlier start would carry over.
    void FlutterBlePeripheralPlugin::ApplyWindowsSettings(const EncodableMap& arguments) {
        if (auto flags = ReadInt(arguments, "windowsflags")) {
            bluetoothLEPublisher.Advertisement().Flags(
                static_cast<BluetoothLEAdvertisementFlags>(*flags));
        }
        else {
            bluetoothLEPublisher.Advertisement().Flags(nullptr);
        }

        // Extended advertising is what lifts the legacy payload limits, so it has
        // to be set before anything that only fits in an extended advertisement.
        try {
            bluetoothLEPublisher.UseExtendedAdvertisement(
                ReadBool(arguments, "windowsuseExtendedAdvertisement").value_or(false));
        }
        catch (...) {
            // Unsupported on this build of Windows.
        }

        try {
            if (auto txPower = ReadInt(arguments, "windowspreferredTransmitPowerLevel")) {
                bluetoothLEPublisher.PreferredTransmitPowerLevelInDBm(
                    static_cast<std::int16_t>(*txPower));
            }
            else {
                bluetoothLEPublisher.PreferredTransmitPowerLevelInDBm(nullptr);
            }
        }
        catch (...) {
            // Unsupported on this build of Windows.
        }

        try {
            bluetoothLEPublisher.IncludeTransmitPowerLevel(
                ReadBool(arguments, "includeTxPowerLevel").value_or(false));
        }
        catch (...) {
            // Unsupported on this build of Windows.
        }
    }


    // MARK: - GATT server

    /**
     * Serves the requested service and advertises it.
     *
     * A Windows GATT service advertises itself through the service provider
     * rather than through the advertisement publisher, and that is also the only
     * way to put a service uuid on air here and be connectable, since the
     * publisher refuses a legacy advertisement carrying one.
     */
    IAsyncOperation<bool> FlutterBlePeripheralPlugin::CreateGattServer(
        uint32_t token,
        winrt::guid service_uuid,
        std::vector<GattCharacteristicRequest> characteristics) {
        auto lifetime = alive_;
        auto ui_thread = ui_thread_;

        // Built into locals and only committed to the plugin once it is whole, so
        // that a stop or a teardown arriving while this is in flight leaves nothing
        // half-served behind.
        auto provider_result = co_await GattServiceProvider::CreateAsync(service_uuid);
        if (provider_result.Error() != BluetoothError::Success) {
            co_return false;
        }
        auto provider = provider_result.ServiceProvider();

        std::vector<ServedCharacteristic> served;
        for (const auto& wanted : characteristics) {
            GattCharacteristicProperties properties = GattCharacteristicProperties::None;
            if (wanted.CanRead()) {
                properties |= GattCharacteristicProperties::Read;
            }
            if (wanted.properties & GattCharacteristicRequest::kWrite) {
                properties |= GattCharacteristicProperties::Write;
            }
            if (wanted.properties & GattCharacteristicRequest::kWriteWithoutResponse) {
                properties |= GattCharacteristicProperties::WriteWithoutResponse;
            }
            if (wanted.properties & GattCharacteristicRequest::kNotify) {
                properties |= GattCharacteristicProperties::Notify;
            }
            if (wanted.properties & GattCharacteristicRequest::kIndicate) {
                properties |= GattCharacteristicProperties::Indicate;
            }

            GattLocalCharacteristicParameters parameters;
            parameters.CharacteristicProperties(properties);
            if ((properties & GattCharacteristicProperties::Read) !=
                GattCharacteristicProperties::None) {
                parameters.ReadProtectionLevel(GattProtectionLevel::Plain);
            }
            if (wanted.CanWrite()) {
                parameters.WriteProtectionLevel(GattProtectionLevel::Plain);
            }

            auto result =
                co_await provider.Service().CreateCharacteristicAsync(wanted.uuid, parameters);
            if (result.Error() != BluetoothError::Success) {
                co_return false;
            }

            ServedCharacteristic entry;
            entry.uuid = wanted.uuid;
            entry.characteristic = result.Characteristic();
            entry.notifies = wanted.CanNotify();
            entry.writable = wanted.CanWrite();
            entry.readable = wanted.CanRead();
            served.push_back(std::move(entry));
        }

        // The plugin is only touched on the UI thread, and only while it is still
        // the service this start was asked for.
        co_await ui_thread;
        if (!lifetime->load() || token != gatt_token_) co_return false;

        gatt_provider_ = provider;
        {
            std::lock_guard<std::mutex> guard(gatt_characteristics_mutex_);
            gatt_characteristics_ = std::move(served);
            for (auto& entry : gatt_characteristics_) {
                // A read goes unanswered without a handler, and the central
                // waits out its own timeout, so anything declared readable gets
                // one whether or not it also notifies.
                if (entry.readable) {
                    entry.read_token = entry.characteristic.ReadRequested(
                        { this, &FlutterBlePeripheralPlugin::OnReadRequested });
                }
                if (entry.notifies) {
                    entry.subscribers_token = entry.characteristic.SubscribedClientsChanged(
                        { this, &FlutterBlePeripheralPlugin::OnSubscribersChanged });
                }
                if (entry.writable) {
                    entry.write_token = entry.characteristic.WriteRequested(
                        { this, &FlutterBlePeripheralPlugin::OnWriteRequested });
                }
            }
        }

        GattServiceProviderAdvertisingParameters advertising_parameters;
        advertising_parameters.IsConnectable(true);
        advertising_parameters.IsDiscoverable(true);
        gatt_provider_.StartAdvertising(advertising_parameters);
        gatt_advertising_ = true;
        co_return true;
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::StartGattServerAndAdvertise(
        std::shared_ptr<std::unique_ptr<flutter::MethodResult<EncodableValue>>> result) {
        auto lifetime = alive_;
        auto ui_thread = ui_thread_;
        auto request = *gatt_request_;

        StopGattServer();
        auto token = ++gatt_token_;
        auto build = std::make_shared<GattBuild>();
        gatt_build_ = build;

        // Windows has never been seen to leave the build hanging, but nothing
        // promises it, so whichever of the build and the timeout ends first
        // answers, the way Android and Apple bound their starts.
        auto settled = std::make_shared<bool>(false);
        TimeOutGattBuild(token, settled, build, result);

        bool served = false;
        try {
            served = co_await CreateGattServer(
                token, request.service_uuid, request.characteristics);
        }
        catch (...) {
            // A coroutine that lets an exception escape takes the process with it,
            // so a radio that fails mid-build is reported instead.
            served = false;
        }

        try {
            co_await ui_thread;
        }
        catch (...) {
            // Only fails while the app is going down; nothing is left to answer.
            co_return;
        }
        if (!lifetime->load() || *settled) co_return;
        *settled = true;
        if (gatt_build_ == build) gatt_build_.reset();

        // There is no result to answer when the radio came up on its own and the
        // held advertisement is being issued rather than a start() waiting on it.
        auto* answer = (result && *result) ? result->get() : nullptr;

        // A stop, a newer start or the radio going off arrived while this one was
        // still building. What it left behind is not this call's to undo, so only
        // the answer is left.
        if (token != gatt_token_) {
            if (answer) AnswerInterruptedBuild(*answer, *build);
            co_return;
        }

        // A held-back start issued when the radio came on skipped publishing the
        // radio's state, expecting this to report one, so a failure reports the
        // radio's state instead.
        if (!served) {
            StopGattServer();
            gatt_request_.reset();
            PublishState(CurrentState());
            if (answer) answer->Error("start_failed", "Failed to serve the GATT service");
            co_return;
        }

        try {
            AnswerStart(result, StartAdvertising());
        }
        catch (...) {
            StopGattServer();
            gatt_request_.reset();
            PublishState(CurrentState());
            if (result && *result) {
                (*result)->Error("start_failed", "Failed to start advertising");
                result->reset();
            }
        }
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::TimeOutGattBuild(
        uint32_t token, std::shared_ptr<bool> settled, std::shared_ptr<GattBuild> build,
        std::shared_ptr<std::unique_ptr<flutter::MethodResult<EncodableValue>>> result) {
        auto alive = alive_;
        auto ui_thread = ui_thread_;
        try {
            co_await winrt::resume_after(kGattBuildTimeout);
            co_await ui_thread;
            if (!*alive || *settled) co_return;
            *settled = true;
            if (gatt_build_ == build) gatt_build_.reset();

            auto* answer = (result && *result) ? result->get() : nullptr;
            if (token != gatt_token_) {
                // Interrupted while building, the same as the build would answer it.
                if (answer) AnswerInterruptedBuild(*answer, *build);
                co_return;
            }

            // Takes the token too, so a build that finishes later stays down.
            StopGattServer();
            gatt_request_.reset();
            PublishState(CurrentState());
            if (answer) {
                answer->Error("ADVERTISE_TIMEOUT",
                    "Windows did not finish building the GATT service within 3000 ms");
            }
        }
        catch (...) {
            // An exception leaving here would take the process with it.
        }
    }

    void FlutterBlePeripheralPlugin::AnswerInterruptedBuild(
        flutter::MethodResult<EncodableValue>& answer, const GattBuild& build) {
        if (build.superseded) {
            answer.Success(static_cast<int>(BluetoothPeripheralState::Ready));
        }
        else if (build.held) {
            // Held back like a start made while the radio was off.
            answer.Success(static_cast<int>(BluetoothPeripheralState::TurnedOff));
        }
        else {
            answer.Error("start_cancelled", "Stopped before the GATT service came up");
        }
    }

    bool FlutterBlePeripheralPlugin::IsAdvertising() const {
        try {
            // A GATT service is advertised by its own provider, so with one there
            // can be something on air without the publisher.
            return gatt_advertising_ ||
                (bluetoothLEPublisher &&
                    bluetoothLEPublisher.Status() ==
                        BluetoothLEAdvertisementPublisherStatus::Started);
        }
        catch (...) {
            return false;
        }
    }

    FlutterBlePeripheralPlugin::ServedCharacteristic*
        FlutterBlePeripheralPlugin::FindCharacteristic(winrt::guid uuid) {
        for (auto& entry : gatt_characteristics_) {
            if (entry.uuid == uuid) return &entry;
        }
        return nullptr;
    }

    bool FlutterBlePeripheralPlugin::AnySubscribed() const {
        for (const auto& entry : gatt_characteristics_) {
            if (entry.subscribed) return true;
        }
        return false;
    }

    void FlutterBlePeripheralPlugin::StopGattServer() {
        // Anything still being built belongs to an earlier start, and must not
        // come up behind this.
        gatt_token_++;

        // Taken out from under the lock first, and only then unregistered:
        // revoking an event waits for a handler that is already running, and that
        // handler may be waiting for this lock to read its payload.
        std::vector<ServedCharacteristic> served;
        std::vector<winrt::guid> was_subscribed;
        {
            std::lock_guard<std::mutex> guard(gatt_characteristics_mutex_);
            served = std::move(gatt_characteristics_);
            gatt_characteristics_.clear();
        }

        for (auto& entry : served) {
            if (entry.subscribed) was_subscribed.push_back(entry.uuid);
            if (entry.read_token) {
                entry.characteristic.ReadRequested(entry.read_token);
            }
            if (entry.subscribers_token) {
                entry.characteristic.SubscribedClientsChanged(entry.subscribers_token);
            }
            if (entry.write_token) {
                entry.characteristic.WriteRequested(entry.write_token);
            }
        }

        if (gatt_provider_) {
            try {
                gatt_provider_.StopAdvertising();
            }
            catch (...) {
                // Already stopped, or the radio went away underneath it.
            }
        }
        gatt_advertising_ = false;
        gatt_provider_ = nullptr;
        ForgetSessions();

        // Nothing is served any more, so anything that was subscribed is not.
        if (subscription_sink_) {
            for (const auto& uuid : was_subscribed) {
                subscription_sink_->Success(EncodableValue(EncodableMap{
                    { EncodableValue("characteristicUuid"), EncodableValue(FormatUuid(uuid)) },
                    { EncodableValue("subscribed"), EncodableValue(false) },
                    { EncodableValue("anySubscribed"), EncodableValue(false) },
                }));
            }
        }
    }

    // Completes a request's deferral, which throws once the request is gone.
    void CompleteDeferral(winrt::Windows::Foundation::Deferral const& deferral) {
        if (!deferral) return;
        try {
            deferral.Complete();
        }
        catch (...) {
            // Already answered or timed out.
        }
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::OnReadRequested(
        GattLocalCharacteristic const& characteristic,
        GattReadRequestedEventArgs const& args) {
        auto lifetime = alive_;
        winrt::Windows::Foundation::Deferral deferral{ nullptr };
        // An exception leaving a fire_and_forget coroutine ends the process, and
        // answering a central that has just disconnected can throw.
        try {
            auto uuid = characteristic.Uuid();
            deferral = args.GetDeferral();
            TrackSession(args.Session());
            auto request = co_await args.GetRequestAsync();
            if (request && lifetime->load()) {
                // A value longer than the MTU is fetched in pieces, each with a
                // larger offset, so only the tail is answered each time. This runs off
                // the UI thread, where sendData replaces the payload, so the tail is
                // taken under the lock rather than answered from the payload itself.
                auto offset = static_cast<size_t>(request.Offset());
                std::optional<std::vector<uint8_t>> tail;
                {
                    std::lock_guard<std::mutex> guard(gatt_characteristics_mutex_);
                    const auto* entry = FindCharacteristic(uuid);
                    if (entry && offset <= entry->last_sent.size()) {
                        tail.emplace(entry->last_sent.begin() + offset, entry->last_sent.end());
                    }
                }

                if (!tail) {
                    request.RespondWithProtocolError(GattProtocolError::InvalidOffset());
                }
                else {
                    DataWriter writer;
                    writer.WriteBytes(*tail);
                    request.RespondWithValue(writer.DetachBuffer());
                }
            }
        }
        catch (...) {
            // The central is gone; there is nobody left to answer.
        }
        CompleteDeferral(deferral);
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::OnWriteRequested(
        GattLocalCharacteristic const& characteristic,
        GattWriteRequestedEventArgs const& args) {
        auto lifetime = alive_;
        auto ui_thread = ui_thread_;
        // Taken before the first suspension, in the order Windows raised the
        // writes: each resumes on its own threadpool thread, so they can reach
        // the UI thread in any order, and a central streaming chunks needs them
        // handed on in the order it sent them.
        auto sequence = write_sequence_++;
        winrt::Windows::Foundation::Deferral deferral{ nullptr };

        std::optional<ReceivedWrite> received;
        // Same as a read: a throw here would end the process.
        try {
            auto uuid = characteristic.Uuid();
            deferral = args.GetDeferral();
            TrackSession(args.Session());
            auto request = co_await args.GetRequestAsync();
            if (request) {
                auto reader = DataReader::FromBuffer(request.Value());
                std::vector<uint8_t> bytes(reader.UnconsumedBufferLength());
                reader.ReadBytes(bytes);

                if (request.Option() == GattWriteOption::WriteWithResponse) {
                    request.Respond();
                }
                received = ReceivedWrite{ uuid, std::move(bytes) };
            }
        }
        catch (...) {
            // Still delivered, as nothing, so the writes behind it are not held up.
        }

        try {
            co_await ui_thread;
            if (lifetime->load()) DeliverWrite(sequence, std::move(received));
        }
        catch (...) {
            // An exception leaving here would take the process with it.
        }
        CompleteDeferral(deferral);
    }

    void FlutterBlePeripheralPlugin::DeliverWrite(
        uint64_t sequence, std::optional<ReceivedWrite> received) {
        pending_writes_[sequence] = std::move(received);
        for (auto it = pending_writes_.find(next_write_); it != pending_writes_.end();
             it = pending_writes_.find(next_write_)) {
            if (it->second && data_received_sink_ && !it->second->data.empty()) {
                data_received_sink_->Success(EncodableValue(EncodableMap{
                    { EncodableValue("characteristicUuid"), EncodableValue(FormatUuid(it->second->uuid)) },
                    { EncodableValue("data"), EncodableValue(it->second->data) },
                }));
            }
            pending_writes_.erase(it);
            next_write_++;
        }
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::OnSubscribersChanged(
        GattLocalCharacteristic const& characteristic,
        winrt::Windows::Foundation::IInspectable const&) {
        auto lifetime = alive_;
        auto ui_thread = ui_thread_;
        // Same as a read: a throw here would end the process.
        try {
            auto uuid = characteristic.Uuid();
            GattLocalCharacteristic source = characteristic;

            co_await ui_thread;
            if (!lifetime->load()) co_return;

            // Read once on the UI thread rather than snapshotted when the event was
            // raised: a subscribe and an unsubscribe close together can reach here
            // in either order, and the current value is right for both.
            auto clients = source.SubscribedClients();
            bool subscribed = clients.Size() > 0;

            // Each central's MTU is reported from its session.
            for (auto const& client : clients) {
                TrackSession(client.Session());
            }

            bool changed = false;
            bool any_subscribed = false;
            {
                std::lock_guard<std::mutex> guard(gatt_characteristics_mutex_);
                if (auto* entry = FindCharacteristic(uuid)) {
                    changed = entry->subscribed != subscribed;
                    entry->subscribed = subscribed;
                }
                any_subscribed = AnySubscribed();
            }

            if (changed) {
                if (subscription_sink_) {
                    subscription_sink_->Success(EncodableValue(EncodableMap{
                        { EncodableValue("characteristicUuid"), EncodableValue(FormatUuid(uuid)) },
                        { EncodableValue("subscribed"), EncodableValue(subscribed) },
                        { EncodableValue("anySubscribed"), EncodableValue(any_subscribed) },
                    }));
                }
                // Windows reports subscribers and never a bare connection, so a
                // subscription is as close as it gets to one, the way Apple reports it.
                if (any_subscribed) {
                    PublishState(PeripheralState::Connected);
                }
                else {
                    // The advertisement may have timed out while a central was
                    // subscribed, and then nothing is on air any more.
                    PublishState(IsAdvertising() ? PeripheralState::Advertising
                                                 : PeripheralState::Idle);
                }
            }
        }
        catch (...) {
            // The subscriber list went away with the radio; the next change reports it.
        }
    }

    void FlutterBlePeripheralPlugin::HandleStart(
        const EncodableValue& call_arguments,
        std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>> result) {
        // Whether this call took down an advertisement that was on air, so a
        // start that then fails can say nothing is any more.
        bool replaced = false;
        try {
            const auto* arguments = std::get_if<EncodableMap>(&call_arguments);
            if (!arguments) {
                result->Error("invalid_arguments", "Arguments are not a map");
                return;
            }

            // A Windows GATT service advertises itself, separately from the
            // publisher, and that is also what makes the peripheral
            // connectable and puts the service uuid on air. The uuids are
            // parsed here rather than where the service is built, since that
            // runs as a coroutine, where a throw would take the process down
            // instead of reaching Dart.
            // Only stored once everything has been checked, so a start that
            // fails validation leaves the service of the one before it alone.
            std::optional<GattRequest> request;
            if (auto service_uuid = ReadString(*arguments, "gattServiceUuid")) {
                auto entry = arguments->find(EncodableValue("gattCharacteristics"));
                const flutter::EncodableList* list = entry == arguments->end()
                    ? nullptr
                    : std::get_if<flutter::EncodableList>(&entry->second);
                if (!list || list->empty()) {
                    throw InvalidArgument("gattServiceUuid needs gattCharacteristics");
                }

                std::vector<GattCharacteristicRequest> characteristics;
                for (const auto& value : *list) {
                    const auto* map = std::get_if<EncodableMap>(&value);
                    if (!map) {
                        throw InvalidArgument("A gatt characteristic must be a map");
                    }
                    auto uuid = ReadString(*map, "uuid");
                    if (!uuid) {
                        throw InvalidArgument("A gatt characteristic needs a uuid");
                    }
                    int bits = 0;
                    auto properties = map->find(EncodableValue("properties"));
                    if (properties != map->end()) {
                        // Not named `small`: windows.h typedefs that to char.
                        if (const auto* bits32 =
                            std::get_if<std::int32_t>(&properties->second)) {
                            bits = *bits32;
                        }
                        else if (const auto* bits64 =
                            std::get_if<std::int64_t>(&properties->second)) {
                            bits = static_cast<int>(*bits64);
                        }
                    }
                    characteristics.push_back(GattCharacteristicRequest{
                        ParseServiceUuid(*uuid).guid,
                        bits,
                    });
                }

                request = GattRequest{
                    ParseServiceUuid(*service_uuid).guid,
                    std::move(characteristics),
                };
            }

            auto advertisement = ParseAdvertisement(*arguments, request.has_value());

            // The payload of a publisher that is on air cannot be swapped out
            // under it, so a running one is stopped and replaced. Its handler
            // goes first, or its Stopped would report over the new one.
            if (bluetoothLEPublisher) {
                auto status = bluetoothLEPublisher.Status();
                if (status == BluetoothLEAdvertisementPublisherStatus::Started ||
                    status == BluetoothLEAdvertisementPublisherStatus::Waiting) {
                    bluetoothLEPublisher.StatusChanged(bluetoothLEPublisherStatusChangedToken);
                    bluetoothLEPublisher.Stop();
                    bluetoothLEPublisher = nullptr;
                    bluetoothLEPublisherStatusChangedToken = {};
                    replaced = true;
                }
            }
            if (!bluetoothLEPublisher) {
                bluetoothLEPublisher = BluetoothLEAdvertisementPublisher();
                bluetoothLEPublisherStatusChangedToken = bluetoothLEPublisher.StatusChanged(
                    { this, &FlutterBlePeripheralPlugin::BluetoothLEPublisher_StatusChanged });
            }
            ApplyAdvertisement(advertisement, *arguments);
            advertisement_has_payload_ = advertisement.HasPayload();
            gatt_request_ = std::move(request);
            if (gatt_build_) {
                gatt_build_->superseded = true;
                gatt_build_.reset();
            }

            // Nothing can be served while the radio is down; the service comes
            // up with the held advertisement once it is back.
            if (gatt_request_ && bluetoothRadio &&
                bluetoothRadio.State() == RadioState::On) {
                auto shared = std::make_shared<
                    std::unique_ptr<flutter::MethodResult<EncodableValue>>>(std::move(result));
                StartGattServerAndAdvertise(shared);
                return;
            }

            StopGattServer();
            auto state = StartAdvertising();
            AnswerStart(
                std::make_shared<std::unique_ptr<flutter::MethodResult<EncodableValue>>>(
                    std::move(result)),
                state);
        }
        catch (const InvalidArgument& error) {
            result->Error("invalid_arguments", error.what());
        }
        catch (...) {
            gatt_request_.reset();
            if (replaced && !gatt_advertising_) PublishState(PeripheralState::Idle);
            result->Error("start_failed", "Failed to start advertising");
        }
    }

    void FlutterBlePeripheralPlugin::HandleStop(
        std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>> result) {
        try {
            AnswerWaitingStart([](flutter::MethodResult<EncodableValue>& waiting) {
                waiting.Error("start_cancelled", "Stopped before the advertisement started");
            });
            advertisement_pending_ = false;
            advertisement_token_++;
            gatt_request_.reset();
            gatt_build_.reset();
            if (bluetoothLEPublisher) {
                bluetoothLEPublisher.Advertisement().ManufacturerData().Clear();
                bluetoothLEPublisher.Advertisement().ServiceUuids().Clear();
                bluetoothLEPublisher.Advertisement().DataSections().Clear();
                bluetoothLEPublisher.Advertisement().LocalName(L"");
                bluetoothLEPublisher.Stop();
            }
            StopGattServer();
            if (!advertisement_has_payload_) {
                // Nothing was on the publisher to report its own stop. Idle
                // with the radio on, and whatever the radio says otherwise.
                PublishState(CurrentState());
            }
            advertisement_has_payload_ = false;
            result->Success(static_cast<int>(BluetoothPeripheralState::Ready));
        }
        catch (...) {
            result->Error("stop_failed", "Failed to stop advertising");
        }
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::TrackSession(GattSession session) {
        auto lifetime = alive_;
        auto ui_thread = ui_thread_;
        try {
            if (!session) co_return;
            auto id = session.DeviceId().Id();
            co_await ui_thread;
            if (!lifetime->load() || tracked_sessions_.count(id)) co_return;

            // A central that only writes, or exchanges its MTU after it
            // subscribed, is only heard about through its session.
            TrackedSession tracked;
            tracked.session = session;
            tracked.pdu_token = session.MaxPduSizeChanged(
                [this, lifetime](GattSession const& sender, IInspectable const&) {
                    if (!lifetime->load()) return;
                    PublishMtuAsync(static_cast<int>(sender.MaxPduSize()));
                });
            tracked.status_token = session.SessionStatusChanged(
                [this, lifetime, id](GattSession const&, GattSessionStatusChangedEventArgs const& args) {
                    if (!lifetime->load() || args.Status() != GattSessionStatus::Closed) return;
                    ForgetSessionAsync(id);
                });
            tracked_sessions_.emplace(id, tracked);
            // Windows reports the PDU size, which is the ATT MTU Dart reports.
            if (mtu_changed_sink_) {
                mtu_changed_sink_->Success(EncodableValue(static_cast<int>(session.MaxPduSize())));
            }
        }
        catch (...) {
            // An exception leaving here would take the process with it.
        }
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::PublishMtuAsync(int mtu) {
        auto lifetime = alive_;
        auto ui_thread = ui_thread_;
        try {
            co_await ui_thread;
            if (lifetime->load() && mtu_changed_sink_) {
                mtu_changed_sink_->Success(EncodableValue(mtu));
            }
        }
        catch (...) {
            // An exception leaving here would take the process with it.
        }
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::ForgetSessionAsync(winrt::hstring id) {
        auto lifetime = alive_;
        auto ui_thread = ui_thread_;
        try {
            co_await ui_thread;
            if (!lifetime->load()) co_return;
            auto it = tracked_sessions_.find(id);
            if (it == tracked_sessions_.end()) co_return;
            auto tracked = it->second;
            tracked_sessions_.erase(it);
            tracked.session.MaxPduSizeChanged(tracked.pdu_token);
            tracked.session.SessionStatusChanged(tracked.status_token);
        }
        catch (...) {
            // An exception leaving here would take the process with it.
        }
    }

    void FlutterBlePeripheralPlugin::ForgetSessions() {
        auto sessions = std::move(tracked_sessions_);
        tracked_sessions_.clear();
        for (auto& [_, tracked] : sessions) {
            try {
                tracked.session.MaxPduSizeChanged(tracked.pdu_token);
                tracked.session.SessionStatusChanged(tracked.status_token);
            }
            catch (...) {
                // Already closed.
            }
        }
    }

    void FlutterBlePeripheralPlugin::HandleMethodCall(
        const flutter::MethodCall<flutter::EncodableValue>& method_call,
        std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>> result) {
        if (method_call.method_name().compare("start") == 0) {
            // Held until the radio has been looked up, the way isSupported is: a
            // start before that would read no radio and answer unsupported.
            // Copied, since the call is gone by the time the lookup ends.
            auto arguments = method_call.arguments() ? *method_call.arguments() : EncodableValue();
            WhenRadioReady([this, arguments,
                            shared = std::make_shared<decltype(result)>(std::move(result))]() {
                HandleStart(arguments, std::move(*shared));
            });
        }
        else if (method_call.method_name().compare("stop") == 0) {
            // Queued behind a start still waiting on the radio, so the two keep
            // their order.
            WhenRadioReady([this, shared = std::make_shared<decltype(result)>(std::move(result))]() {
                HandleStop(std::move(*shared));
            });
        } else if (method_call.method_name().compare("isAdvertising") == 0) {
            result->Success(IsAdvertising());
        }
        else if (method_call.method_name().compare("isSupported") == 0) {
            WhenRadioReady([this, shared = std::shared_ptr(std::move(result))]() {
                bool supported = false;
                try {
                    supported = bluetoothRadio != nullptr &&
                        bluetoothRadio.State() != RadioState::Disabled;
                }
                catch (...) {
                    // The radio went away between finding it and reading it.
                }
                shared->Success(supported);
            });
            return;
        }
        else if (method_call.method_name().compare("isBluetoothOn") == 0) {
            WhenRadioReady([this, shared = std::shared_ptr(std::move(result))]() {
                bool isOn = false;
                try {
                    if (bluetoothRadio) {
                        isOn = (bluetoothRadio.State() == RadioState::On);
                    }
                }
                catch (...) {
                    isOn = false;
                }
                shared->Success(isOn);
            });
            return;
        }
        else if (method_call.method_name().compare("isConnected") == 0) {
            // Windows reports subscribers rather than connections, so this is the
            // same answer as isSubscribed. Documented as such on the Dart side.
            std::lock_guard<std::mutex> guard(gatt_characteristics_mutex_);
            result->Success(AnySubscribed());
        }
        else if (method_call.method_name().compare("isSubscribed") == 0) {
            // A uuid asks about one characteristic; without one the answer covers
            // every characteristic that can notify.
            const auto* named = std::get_if<std::string>(method_call.arguments());
            std::lock_guard<std::mutex> guard(gatt_characteristics_mutex_);
            if (!named) {
                result->Success(AnySubscribed());
                return;
            }
            try {
                const auto* entry = FindCharacteristic(ParseServiceUuid(*named).guid);
                result->Success(entry && entry->subscribed);
            }
            catch (const InvalidArgument&) {
                result->Success(false);
            }
        }
        else if (method_call.method_name().compare("sendData") == 0) {
            const auto* arguments = std::get_if<EncodableMap>(method_call.arguments());
            const auto* bytes = arguments ? ReadRawBytes(*arguments, "data") : nullptr;
            if (!bytes) {
                result->Error("INVALID_ARGUMENT", "Data must be a byte array");
                return;
            }

            auto named = ReadString(*arguments, "characteristicUuid");

            GattLocalCharacteristic target{ nullptr };
            {
                std::lock_guard<std::mutex> guard(gatt_characteristics_mutex_);

                std::vector<ServedCharacteristic*> notifying;
                for (auto& entry : gatt_characteristics_) {
                    if (entry.notifies) notifying.push_back(&entry);
                }
                if (notifying.empty()) {
                    result->Error("NOT_INITIALIZED", "No GATT server is running");
                    return;
                }

                ServedCharacteristic* entry = nullptr;
                if (named) {
                    try {
                        entry = FindCharacteristic(ParseServiceUuid(*named).guid);
                    }
                    catch (const InvalidArgument& error) {
                        result->Error("INVALID_ARGUMENT", error.what());
                        return;
                    }
                    if (!entry || !entry->notifies) {
                        result->Error(
                            "SEND_FAILED",
                            "The GATT service does not notify on that characteristic");
                        return;
                    }
                }
                else if (notifying.size() == 1) {
                    // Without a uuid there is an answer only while the service
                    // notifies on exactly one characteristic, which is the case for
                    // the default pair.
                    entry = notifying.front();
                }
                else {
                    result->Error(
                        "SEND_FAILED",
                        "The GATT service has several notifying characteristics; name one");
                    return;
                }

                // The subscribers are gone with the radio when these throw, which
                // is reported as nobody listening.
                size_t subscribers = 0;
                size_t limit = 0;
                try {
                    auto clients = entry->characteristic.SubscribedClients();
                    subscribers = clients.Size();
                    for (auto const& client : clients) {
                        auto size = static_cast<size_t>(client.MaxNotificationSize());
                        if (limit == 0 || size < limit) limit = size;
                    }
                }
                catch (...) {
                    subscribers = 0;
                }
                if (subscribers == 0) {
                    result->Error(
                        "SEND_FAILED",
                        "No central is subscribed to that characteristic");
                    return;
                }
                // Windows would cut a longer payload short for the central that
                // takes the least, so it is refused instead, as Android and
                // Apple refuse it.
                if (bytes->size() > limit) {
                    result->Error(
                        "SEND_FAILED",
                        "The payload is " + std::to_string(bytes->size()) +
                            " bytes, more than the " + std::to_string(limit) +
                            " a subscribed central takes");
                    return;
                }

                entry->last_sent = *bytes;
                target = entry->characteristic;
            }

            try {
                DataWriter writer;
                writer.WriteBytes(*bytes);
                // Detached before the result is moved, so a throw here still
                // has the result to answer.
                auto value = writer.DetachBuffer();
                // Windows queues this itself, so there is no backpressure to
                // handle the way Android and Apple need it.
                SendDataAsync(target, value,
                    std::make_shared<std::unique_ptr<flutter::MethodResult<EncodableValue>>>(
                        std::move(result)));
            }
            catch (...) {
                result->Error("SEND_FAILED", "Failed to notify the subscribed centrals");
            }
        }
        else if (method_call.method_name().compare("openAppSettings") == 0) {
            // A Flutter app on Windows is unpackaged and has no settings page of
            // its own, so this opens Settings itself.
            ShellExecuteW(nullptr, L"open", L"ms-settings:", nullptr, nullptr, SW_SHOWNORMAL);
            result->Success(true);
        }
        else if (method_call.method_name().compare("openNearbyShareSettings") == 0) {
            ShellExecuteW(nullptr, L"open", L"ms-settings:crossdevice", nullptr, nullptr, SW_SHOWNORMAL);
            result->Success(true);
        }
        else if (method_call.method_name().compare("openBluetoothSettings") == 0) {
            ShellExecuteW(nullptr, L"open", L"ms-settings:bluetooth", nullptr, nullptr, SW_SHOWNORMAL);
            result->Success(true);
        }
        else if (method_call.method_name().compare("isNearbyShareEnabled") == 0) {
            bool enabled = false;
            HKEY hKey;
            if (RegOpenKeyExW(HKEY_CURRENT_USER,
                L"Software\\Microsoft\\Windows\\CurrentVersion\\CDP",
                0, KEY_READ, &hKey) == ERROR_SUCCESS) {
                DWORD value = 0;
                DWORD size = sizeof(value);
                if (RegQueryValueExW(hKey, L"NearShareChannelUserAuthzPolicy",
                    nullptr, nullptr, (LPBYTE)&value, &size) == ERROR_SUCCESS) {
                    enabled = (value > 0);
                }
                RegCloseKey(hKey);
            }
            result->Success(enabled);
        }
        else if (method_call.method_name().compare("isShareAcrossDevicesEnabled") == 0) {
            // Windows ships with this on, so a value that was never written
            // counts as on.
            DWORD value = 1;
            DWORD size = sizeof(value);
            RegGetValueW(HKEY_CURRENT_USER, kCdpKey, kShareAcrossDevicesValue,
                RRF_RT_REG_DWORD, nullptr, &value, &size);
            result->Success(value > 0);
        }
        else if (method_call.method_name().compare("setShareAcrossDevicesEnabled") == 0 ||
            method_call.method_name().compare("setNearbyShareEnabled") == 0) {
            const auto* enabled = std::get_if<bool>(method_call.arguments());
            if (!enabled) {
                result->Error("INVALID_ARGUMENT", "Expected a bool");
                return;
            }
            const auto name =
                method_call.method_name().compare("setNearbyShareEnabled") == 0
                    ? kNearbyShareValue
                    : kShareAcrossDevicesValue;
            // 1 is "My devices only". The connected devices service watches
            // the value, so the change is live.
            DWORD value = *enabled ? 1 : 0;
            auto written = RegSetKeyValueW(HKEY_CURRENT_USER, kCdpKey, name,
                REG_DWORD, &value, sizeof(value));
            result->Success(written == ERROR_SUCCESS);
        }
        else if (method_call.method_name().compare("isExtendedAdvertisingSupported") == 0) {
            auto shared_result = std::make_shared<std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>>>(std::move(result));
            IsExtendedAdvertisingSupportedAsync(std::move(shared_result));
        }
        else if (method_call.method_name().compare("enableBluetooth") == 0) {
            // Move result to shared_ptr for use in async coroutine
            auto shared_result = std::make_shared<std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>>>(std::move(result));
            EnableBluetoothAsync(std::move(shared_result));
        }
        else if (method_call.method_name().compare("hasLocationPermission") == 0) {
            // Deliberately not Geolocator::RequestAccessAsync, which prompts:
            // checking whether the permission is held must not ask for it.
            result->Success(HasLocationConsent());
        }
        else if (method_call.method_name().compare("requestLocationPermission") == 0) {
            auto shared_result = std::make_shared<std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>>>(std::move(result));
            RequestLocationPermissionAsync(std::move(shared_result));
        }
        else if (method_call.method_name().compare("openLocationSettings") == 0) {
            ShellExecuteW(nullptr, L"open", L"ms-settings:privacy-location", nullptr, nullptr, SW_SHOWNORMAL);
            result->Success(true);
        }
        else {
            result->NotImplemented();
        }
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::SendDataAsync(
        GattLocalCharacteristic characteristic, IBuffer value,
        std::shared_ptr<std::unique_ptr<flutter::MethodResult<EncodableValue>>> result) {
        auto alive = alive_;
        auto ui_thread = ui_thread_;
        // Answered once every subscribed central has taken the notification or
        // failed to, rather than as soon as it was queued.
        size_t failed = 0;
        size_t sent = 0;
        bool threw = false;
        try {
            auto results = co_await characteristic.NotifyValueAsync(value);
            for (auto const& client_result : results) {
                sent++;
                if (client_result.Status() != GattCommunicationStatus::Success) failed++;
            }
        }
        catch (...) {
            threw = true;
        }

        try {
            co_await ui_thread;
            if (!*alive || !*result) co_return;
            if (threw) {
                (*result)->Error("SEND_FAILED", "Failed to notify the subscribed centrals");
            }
            else if (failed > 0) {
                (*result)->Error("SEND_FAILED",
                    std::to_string(failed) + " of " + std::to_string(sent) +
                        " subscribed centrals did not take the notification");
            }
            else {
                (*result)->Success();
            }
        }
        catch (...) {
            // An exception leaving here would take the process with it.
        }
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::BluetoothLEPublisher_StatusChanged(
        BluetoothLEAdvertisementPublisher sender,
        BluetoothLEAdvertisementPublisherStatusChangedEventArgs args)
    {
        auto alive = alive_;
        auto ui_thread = ui_thread_;
        auto peripheralState = PeripheralState::Unknown;
        auto status = BluetoothLEAdvertisementPublisherStatus::Created;
        auto error = BluetoothError::Success;

        try {
            status = args.Status();
            error = args.Error();
            switch (status) {
                case BluetoothLEAdvertisementPublisherStatus::Created:
                case BluetoothLEAdvertisementPublisherStatus::Waiting:
                case BluetoothLEAdvertisementPublisherStatus::Stopping:
                case BluetoothLEAdvertisementPublisherStatus::Stopped:
                    peripheralState = PeripheralState::Idle;
                    break;
                case BluetoothLEAdvertisementPublisherStatus::Started:
                    peripheralState = PeripheralState::Advertising;
                    break;
                case BluetoothLEAdvertisementPublisherStatus::Aborted:
                    switch (args.Error()) {
                        case BluetoothError::RadioNotAvailable:
                            // No radio at all, or adapter disabled in Device Manager → unsupported.
                            // Radio present but soft-off → poweredOff.
                            peripheralState = (!bluetoothRadio ||
                                bluetoothRadio.State() == RadioState::Disabled)
                                ? PeripheralState::Unsupported
                                : PeripheralState::PoweredOff;
                            break;
                        case BluetoothError::ResourceInUse:
                            // Something else holds the radio, such as Nearby Sharing.
                            peripheralState = PeripheralState::Unauthorized;
                            break;
                        case BluetoothError::NotSupported:
                        case BluetoothError::TransportNotSupported:
                            peripheralState = PeripheralState::Unsupported;
                            break;
                        case BluetoothError::DisabledByPolicy:
                        case BluetoothError::DisabledByUser:
                        case BluetoothError::ConsentRequired:
                            peripheralState = PeripheralState::Unauthorized;
                            break;
                        default:
                            break;
                    }
                    break;
                default:
                    break;
            }
        }
        catch (...) {
            peripheralState = PeripheralState::Unknown;
        }

        try {
            // Switch back to UI thread before sending to Flutter
            co_await ui_thread;
            if (!*alive) co_return;
            // A publisher that was replaced can still have a status in flight.
            if (sender != bluetoothLEPublisher) co_return;
            // The advertisement ending, at its timeout for one, leaves a
            // subscribed central connected to the service.
            bool keep_connected = false;
            if (peripheralState == PeripheralState::Idle) {
                std::lock_guard<std::mutex> guard(gatt_characteristics_mutex_);
                keep_connected = AnySubscribed();
            }
            if (!keep_connected) PublishState(peripheralState);

            if (status == BluetoothLEAdvertisementPublisherStatus::Started) {
                AnswerWaitingStart([](flutter::MethodResult<EncodableValue>& waiting) {
                    waiting.Success(static_cast<int>(BluetoothPeripheralState::Ready));
                });
            }
            else if (status == BluetoothLEAdvertisementPublisherStatus::Aborted) {
                bool answered = AnswerWaitingStart(
                    [error](flutter::MethodResult<EncodableValue>& waiting) {
                        waiting.Error("start_failed",
                            "Windows refused the advertisement: " + DescribeBluetoothError(error));
                    });
                // Torn down the same as a start that timed out, so the service
                // and the advertise timeout do not outlive the failed start.
                if (answered) {
                    advertisement_token_++;
                    gatt_request_.reset();
                    StopGattServer();
                }
            }
        }
        catch (...) {
            // An exception leaving here would take the process with it.
        }
    }

    void FlutterBlePeripheralPlugin::AnswerStart(
        SharedResult result, BluetoothPeripheralState state) {
        if (!result || !*result) return;
        // Only the publisher says whether Windows took the advertisement; held
        // back, or with the GATT service as the one thing on air, there is
        // nothing more to wait for.
        if (state != BluetoothPeripheralState::Ready || !advertisement_has_payload_) {
            (*result)->Success(static_cast<int>(state));
            result->reset();
            return;
        }
        // A start still waiting was replaced by this one, which answers for it.
        AnswerWaitingStart([](flutter::MethodResult<EncodableValue>& waiting) {
            waiting.Success(static_cast<int>(BluetoothPeripheralState::Ready));
        });
        waiting_start_ = std::move(result);
        TimeOutWaitingStart(++waiting_start_id_);
    }

    bool FlutterBlePeripheralPlugin::AnswerWaitingStart(
        const std::function<void(flutter::MethodResult<EncodableValue>&)>& answer) {
        auto waiting = std::move(waiting_start_);
        waiting_start_ = nullptr;
        if (!waiting || !*waiting) return false;
        answer(**waiting);
        waiting->reset();
        return true;
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::TimeOutWaitingStart(uint32_t id) {
        auto alive = alive_;
        auto ui_thread = ui_thread_;
        try {
            co_await winrt::resume_after(kStartTimeout);
            co_await ui_thread;
            if (!*alive || id != waiting_start_id_ || !waiting_start_) co_return;

            AnswerWaitingStart([](flutter::MethodResult<EncodableValue>& waiting) {
                waiting.Error("ADVERTISE_TIMEOUT",
                    "Windows did not report the advertisement started within 3000 ms");
            });
            // Not left trying on its own after start() gave up on it. The
            // publisher reports the stop, which moves the state back to idle.
            advertisement_token_++;
            gatt_request_.reset();
            StopGattServer();
            if (bluetoothLEPublisher) bluetoothLEPublisher.Stop();
        }
        catch (...) {
            // An exception leaving here would take the process with it.
        }
    }

    std::string FlutterBlePeripheralPlugin::DescribeBluetoothError(BluetoothError error) {
        switch (error) {
            case BluetoothError::RadioNotAvailable: return "the radio is not available";
            case BluetoothError::ResourceInUse: return "the radio is in use by something else";
            case BluetoothError::DeviceNotConnected: return "the device is not connected";
            case BluetoothError::NotSupported: return "not supported by this adapter";
            case BluetoothError::DisabledByPolicy: return "disabled by policy";
            case BluetoothError::DisabledByUser: return "disabled by the user";
            case BluetoothError::ConsentRequired: return "consent is required";
            case BluetoothError::TransportNotSupported: return "the transport is not supported";
            default: return "error " + std::to_string(static_cast<int>(error));
        }
    }

    void FlutterBlePeripheralPlugin::PublishState(PeripheralState state) {
        // A radio going down is reported by both the publisher and the radio
        // itself, so the same state arrives twice; the repeat says nothing new.
        if (state == peripheral_state_) {
            return;
        }
        peripheral_state_ = state;
        SendCurrentState();
    }

    void FlutterBlePeripheralPlugin::SendCurrentState() {
        if (state_changed_sink_) {
            state_changed_sink_->Success(
                flutter::EncodableValue(static_cast<int>(peripheral_state_)));
        }
    }

    void FlutterBlePeripheralPlugin::SendCurrentSubscriptions() {
        if (!subscription_sink_) return;
        std::vector<winrt::guid> subscribed;
        {
            std::lock_guard<std::mutex> guard(gatt_characteristics_mutex_);
            for (const auto& entry : gatt_characteristics_) {
                if (entry.subscribed) subscribed.push_back(entry.uuid);
            }
        }
        for (const auto& uuid : subscribed) {
            subscription_sink_->Success(EncodableValue(EncodableMap{
                { EncodableValue("characteristicUuid"), EncodableValue(FormatUuid(uuid)) },
                { EncodableValue("subscribed"), EncodableValue(true) },
                { EncodableValue("anySubscribed"), EncodableValue(true) },
            }));
        }
    }

    PeripheralState FlutterBlePeripheralPlugin::CurrentState() const {
        try {
            return bluetoothRadio ? StateOf(bluetoothRadio.State())
                                  : PeripheralState::Unsupported;
        }
        catch (...) {
            // The radio went away between finding it and reading it.
            return PeripheralState::Unsupported;
        }
    }

    PeripheralState FlutterBlePeripheralPlugin::StateOf(RadioState radio_state) const {
        switch (radio_state) {
            case RadioState::On:
                return PeripheralState::Idle;
            case RadioState::Off:
                return PeripheralState::PoweredOff;
            case RadioState::Disabled:
                // Adapter disabled in Device Manager.
                return PeripheralState::Unsupported;
            default:
                return PeripheralState::Unknown;
        }
    }

    bool FlutterBlePeripheralPlugin::StartPendingAdvertisement() {
        if (!advertisement_pending_ || !bluetoothLEPublisher || !bluetoothRadio) {
            return false;
        }

        try {
            // Reading the state throws once the radio has gone away, which leaves
            // the advertisement pending rather than issuing it into nothing.
            if (bluetoothRadio.State() != RadioState::On) {
                return false;
            }

            advertisement_pending_ = false;
            // The service was held back with the advertisement, since nothing can
            // be served while the radio is down. It issues the advertisement
            // itself once it is up, with nobody left waiting on the answer.
            if (gatt_request_) {
                StartGattServerAndAdvertise(nullptr);
                return true;
            }
            bluetoothLEPublisher.Start();
            ArmAdvertiseTimeout();
            return true;
        }
        catch (...) {
            return false;
        }
    }

    void FlutterBlePeripheralPlugin::ArmAdvertiseTimeout() {
        // Anything that starts or stops advertising takes a new token, so that a
        // timeout left over from an earlier advertisement does not end this one.
        advertisement_token_++;
        if (advertise_timeout_ > std::chrono::milliseconds::zero()) {
            StopAfterTimeout(advertise_timeout_, advertisement_token_);
        }
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::StopAfterTimeout(
        std::chrono::milliseconds timeout, uint32_t token) {
        auto alive = alive_;
        auto ui_thread = ui_thread_;
        try {
            co_await winrt::resume_after(timeout);
            co_await ui_thread;
        }
        catch (...) {
            co_return;
        }
        if (!*alive || token != advertisement_token_) co_return;

        try {
            // The publisher reports the stop itself, which is what moves the state
            // back to idle.
            if (bluetoothLEPublisher &&
                bluetoothLEPublisher.Status() == BluetoothLEAdvertisementPublisherStatus::Started) {
                bluetoothLEPublisher.Stop();
            }
            // The service keeps serving whoever is already connected, the same as
            // an Android advertise timeout leaves its GATT server up; only what is
            // on air ends here.
            if (gatt_provider_ && gatt_advertising_) {
                gatt_provider_.StopAdvertising();
                gatt_advertising_ = false;
                bool any_subscribed = false;
                {
                    std::lock_guard<std::mutex> guard(gatt_characteristics_mutex_);
                    any_subscribed = AnySubscribed();
                }
                // A central still subscribed stays connected to the service.
                if (!advertisement_has_payload_ && !any_subscribed) {
                    PublishState(PeripheralState::Idle);
                }
            }
        }
        catch (...) {
            // Nothing useful to do; the advertisement stays up.
        }
    }

    BluetoothPeripheralState FlutterBlePeripheralPlugin::StartAdvertising() {
        // Starting while the radio is down only earns an Aborted status a moment
        // later, so hold the advertisement and issue it once the radio comes up.
        if (!bluetoothRadio) {
            advertisement_pending_ = true;
            return BluetoothPeripheralState::Unsupported;
        }
        auto radioState = bluetoothRadio.State();
        if (radioState != RadioState::On) {
            advertisement_pending_ = true;
            return radioState == RadioState::Disabled
                ? BluetoothPeripheralState::Unsupported
                : BluetoothPeripheralState::TurnedOff;
        }

        advertisement_pending_ = false;
        if (advertisement_has_payload_) {
            bluetoothLEPublisher.Start();
        }
        else {
            // Only the publisher reports its own status, so with the GATT service
            // as the one thing on air the state is reported here instead.
            PublishState(PeripheralState::Advertising);
        }
        ArmAdvertiseTimeout();
        return BluetoothPeripheralState::Ready;
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::EnableBluetoothAsync(
        std::shared_ptr<std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>>> result)
    {
        auto alive = alive_;
        auto ui_thread = ui_thread_;
        bool success = false;

        try {
            if (bluetoothRadio) {
                auto accessStatus = co_await Radio::RequestAccessAsync();
                if (accessStatus == RadioAccessStatus::Allowed) {
                    auto setResult = co_await bluetoothRadio.SetStateAsync(RadioState::On);
                    success = (setResult == RadioAccessStatus::Allowed);
                }
            }
        }
        catch (...) {
            success = false;
        }

        try {
            // Switch back to UI thread before returning result
            co_await ui_thread;
            if (!*alive) co_return;
            if (*result) {
                (*result)->Success(flutter::EncodableValue(success));
            }
        }
        catch (...) {
            // An exception leaving here would take the process with it.
        }
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::IsExtendedAdvertisingSupportedAsync(
        std::shared_ptr<std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>>> result)
    {
        auto alive = alive_;
        auto ui_thread = ui_thread_;
        bool supported = false;

        try {
            auto adapter = co_await BluetoothAdapter::GetDefaultAsync();
            supported = adapter && adapter.IsExtendedAdvertisingSupported();
        }
        catch (...) {
            // Older than Windows 10 2004, which cannot ask.
            supported = false;
        }

        try {
            co_await ui_thread;
            if (!*alive) co_return;
            if (*result) {
                (*result)->Success(flutter::EncodableValue(supported));
            }
        }
        catch (...) {
            // An exception leaving here would take the process with it.
        }
    }

    // Whether location access is allowed, read from the consent store Settings
    // writes it to. Three switches have to agree: "Location for this device"
    // (the machine value), "Let apps access your location" (the user value) and
    // "Let desktop apps access your location" (the user's NonPackaged value),
    // which is the one that governs an unpackaged app such as a Flutter one.
    // Any of them set to Deny blocks location.
    bool FlutterBlePeripheralPlugin::HasLocationConsent() const {
        constexpr auto path =
            L"Software\\Microsoft\\Windows\\CurrentVersion\\CapabilityAccessManager\\ConsentStore\\location";
        constexpr auto non_packaged_path =
            L"Software\\Microsoft\\Windows\\CurrentVersion\\CapabilityAccessManager\\ConsentStore\\location\\NonPackaged";

        bool allowed = false;
        const std::pair<HKEY, const wchar_t*> switches[] = {
            { HKEY_LOCAL_MACHINE, path },
            { HKEY_CURRENT_USER, path },
            { HKEY_CURRENT_USER, non_packaged_path },
        };
        for (const auto& [root, subkey] : switches) {
            wchar_t value[16] = {};
            DWORD size = sizeof(value);
            if (RegGetValueW(root, subkey, L"Value", RRF_RT_REG_SZ, nullptr, value, &size) !=
                ERROR_SUCCESS) {
                continue;
            }
            if (_wcsicmp(value, L"Deny") == 0) return false;
            if (_wcsicmp(value, L"Allow") == 0) allowed = true;
        }
        return allowed;
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::RequestLocationPermissionAsync(
        std::shared_ptr<std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>>> result)
    {
        auto alive = alive_;
        auto ui_thread = ui_thread_;
        bool granted = false;

        try {
            // Prompts the user when the permission has not been decided yet.
            auto accessStatus = co_await Geolocator::RequestAccessAsync();
            granted = (accessStatus == GeolocationAccessStatus::Allowed);
        }
        catch (...) {
            granted = false;
        }

        try {
            co_await ui_thread;
            if (!*alive) co_return;
            if (*result) {
                (*result)->Success(flutter::EncodableValue(granted));
            }
        }
        catch (...) {
            // An exception leaving here would take the process with it.
        }
    }

    winrt::fire_and_forget FlutterBlePeripheralPlugin::OnRadioStateChanged(Radio sender, IInspectable args) {
        auto alive = alive_;
        auto ui_thread = ui_thread_;
        try {
            auto radioState = RadioState::Unknown;
            try {
                radioState = sender.State();
            }
            catch (...) {
                radioState = RadioState::Unknown;
            }

            co_await ui_thread;
            if (!*alive) co_return;

            // A radio going down takes the service and its centrals with it,
            // which the provider does not report, so the service is dropped here
            // the way Android and Apple drop theirs. A start held back while the
            // radio is off keeps its request and builds it again.
            if (radioState != RadioState::On) {
                // A service still being built goes down with the radio too, and
                // is built again with the held advertisement once it is back.
                if (gatt_build_ && gatt_request_) {
                    gatt_build_->held = true;
                    gatt_build_.reset();
                    advertisement_pending_ = true;
                }
                StopGattServer();
            }

            if (!StartPendingAdvertisement()) {
                PublishState(StateOf(radioState));
            }
        }
        catch (...) {
            // Ignore state change errors
        }
    }

}  // namespace flutter_ble_peripheral
