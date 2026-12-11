#ifndef FLUTTER_PLUGIN_FLUTTER_BLE_PERIPHERAL_PLUGIN_H_
#define FLUTTER_PLUGIN_FLUTTER_BLE_PERIPHERAL_PLUGIN_H_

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
#include <winrt/Windows.Devices.Geolocation.h>

#include <flutter/method_channel.h>
#include <flutter/basic_message_channel.h>
#include <flutter/event_channel.h>
#include <flutter/event_stream_handler_functions.h>
#include <flutter/plugin_registrar_windows.h>
#include <flutter/standard_method_codec.h>
#include <flutter/standard_message_codec.h>

#include "models/peripheral_state.h"

#include <atomic>
#include <chrono>
#include <functional>
#include <string>
#include <vector>
#include <map>
#include <memory>
#include <mutex>
#include <optional>

namespace flutter_ble_peripheral {

    using namespace winrt;
    using namespace winrt::Windows::Foundation;
    using namespace winrt::Windows::Foundation::Collections;
    using namespace winrt::Windows::Storage::Streams;
    using namespace winrt::Windows::Devices::Radios;
    using namespace winrt::Windows::Devices::Bluetooth;
    using namespace winrt::Windows::Devices::Bluetooth::Advertisement;
    using namespace winrt::Windows::Devices::Bluetooth::GenericAttributeProfile;
    using namespace winrt::Windows::Devices::Enumeration;
    using namespace winrt::Windows::Devices::Geolocation;

    using flutter::EncodableMap;
    using flutter::EncodableValue;
    using models::BluetoothPeripheralState;
    using models::PeripheralState;



    class FlutterBlePeripheralPlugin : public flutter::Plugin {
    public:
        static void RegisterWithRegistrar(flutter::PluginRegistrarWindows* registrar);

        FlutterBlePeripheralPlugin();

        virtual ~FlutterBlePeripheralPlugin();

        // Disallow copy and assign.
        FlutterBlePeripheralPlugin(const FlutterBlePeripheralPlugin&) = delete;
        FlutterBlePeripheralPlugin& operator=(const FlutterBlePeripheralPlugin&) = delete;

    private:
        winrt::fire_and_forget InitializeAsync();

        // Called when a method is called on this plugin's channel from Dart.
        void HandleMethodCall(
            const flutter::MethodCall<flutter::EncodableValue>& method_call,
            std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>> result);

        // Serve start and stop once the radio has been looked up.
        void HandleStart(
            const EncodableValue& call_arguments,
            std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>> result);
        void HandleStop(std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>> result);

        // The advertisement payload Dart asked for, read and checked before
        // anything on the publisher changes.
        struct AdvertisementRequest {
            std::chrono::milliseconds timeout{ 0 };
            std::optional<std::vector<uint8_t>> manufacturer_data;
            uint16_t manufacturer_id = 0;
            // The whole service data section, uuid included.
            std::optional<std::vector<uint8_t>> service_data;
            uint8_t service_data_type = 0;

            // It can come out empty only when a GATT service is served alongside
            // it, which puts itself on air.
            bool HasPayload() const { return manufacturer_data || service_data; }
        };

        // Reads the payload from the arguments Dart sent, throwing
        // InvalidArgument on anything malformed.
        static AdvertisementRequest ParseAdvertisement(
            const EncodableMap& arguments, bool serving_gatt);

        // Puts a parsed payload, and the Windows settings, on the publisher.
        void ApplyAdvertisement(
            const AdvertisementRequest& request, const EncodableMap& arguments);

        // Applies the WindowsAdvertiseSettings fields, which sit on the publisher
        // rather than on the advertisement.
        void ApplyWindowsSettings(const EncodableMap& arguments);

        // One characteristic Dart asked the peripheral to serve. `properties` is
        // the bitmask this package defines in `GattCharacteristicProperty`, not
        // WinRT's own, so that the three platforms decode the same numbers.
        struct GattCharacteristicRequest {
            winrt::guid uuid;
            int properties;

            static constexpr int kRead = 1;
            static constexpr int kWrite = 2;
            static constexpr int kWriteWithoutResponse = 4;
            static constexpr int kNotify = 8;
            static constexpr int kIndicate = 16;

            bool CanNotify() const { return (properties & (kNotify | kIndicate)) != 0; }
            bool CanWrite() const {
                return (properties & (kWrite | kWriteWithoutResponse)) != 0;
            }
            // One that notifies is readable too, so a central which subscribes
            // late can still pick up the payload sent last.
            bool CanRead() const { return (properties & kRead) != 0 || CanNotify(); }
        };

        // A characteristic being served, with what it is subscribed to by and the
        // payload sent on it last.
        struct ServedCharacteristic {
            winrt::guid uuid{};
            GattLocalCharacteristic characteristic{ nullptr };
            bool notifies = false;
            bool writable = false;
            bool readable = false;
            winrt::event_token read_token{};
            winrt::event_token write_token{};
            winrt::event_token subscribers_token{};

            // The payload sendData was given last for this characteristic, handed
            // back to a central that reads it. A read is answered off the UI
            // thread, where sendData replaces it, so it is guarded.
            std::vector<uint8_t> last_sent;

            // The last subscription state published for it, so only changes are
            // sent.
            bool subscribed = false;
        };

        // Serves the GATT service Dart asked for, with its characteristics, and
        // advertises it as connectable. Reports whether it came up.
        IAsyncOperation<bool> CreateGattServer(
            uint32_t token,
            winrt::guid service_uuid,
            std::vector<GattCharacteristicRequest> characteristics);

        // The characteristic being served under `uuid`, or nullptr.
        ServedCharacteristic* FindCharacteristic(winrt::guid uuid);

        // Serves the requested GATT service and then issues the advertisement,
        // answering the start() that asked for both. The service has to be up
        // before start() can report success, so the answer is deferred until it
        // is rather than sent while it is still being built.
        winrt::fire_and_forget StartGattServerAndAdvertise(
            std::shared_ptr<std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>>> result);

        // Notifies the subscribed centrals and answers sendData with how that went.
        winrt::fire_and_forget SendDataAsync(
            GattLocalCharacteristic characteristic, IBuffer value,
            std::shared_ptr<std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>>> result);

        // Why a build still in flight lost its token, when it was not a stop.
        struct GattBuild {
            // A newer start took over and answers its own caller.
            bool superseded = false;
            // The radio went off; the build is redone once it is back.
            bool held = false;
        };
        // The build in flight, if any. UI thread.
        std::shared_ptr<GattBuild> gatt_build_;

        // Gives up on a GATT build Windows has not finished after
        // kGattBuildTimeout, unless `settled` says the build already answered.
        winrt::fire_and_forget TimeOutGattBuild(
            uint32_t token, std::shared_ptr<bool> settled,
            std::shared_ptr<GattBuild> build,
            std::shared_ptr<std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>>> result);
        static constexpr std::chrono::milliseconds kGattBuildTimeout{ 3000 };

        // Answers a start whose build lost its token before it came up.
        static void AnswerInterruptedBuild(
            flutter::MethodResult<flutter::EncodableValue>& answer, const GattBuild& build);

        // Whether anything is on air, from either the publisher or the service.
        bool IsAdvertising() const;

        // Tears the GATT service down and stops advertising it.
        void StopGattServer();

        // Whether any central is subscribed to any notifying characteristic.
        bool AnySubscribed() const;

        // Hands a central the value sendData sent last on that characteristic.
        winrt::fire_and_forget OnReadRequested(
            GattLocalCharacteristic const& characteristic,
            GattReadRequestedEventArgs const& args);

        // Forwards what a central wrote to the RX characteristic to Dart.
        winrt::fire_and_forget OnWriteRequested(
            GattLocalCharacteristic const& characteristic,
            GattWriteRequestedEventArgs const& args);

        // A write a central made, waiting its turn to be handed to Dart.
        struct ReceivedWrite {
            winrt::guid uuid;
            std::vector<uint8_t> data;
        };

        // Hands writes to Dart in the order Windows raised them: this one, and
        // any held back waiting for it. An empty `received` only moves the order
        // on. UI thread.
        void DeliverWrite(uint64_t sequence, std::optional<ReceivedWrite> received);

        // Numbers each write as it is raised, off the UI thread.
        std::atomic<uint64_t> write_sequence_{ 0 };
        // The next write to hand on, and the ones that arrived ahead of it.
        uint64_t next_write_ = 0;
        std::map<uint64_t, std::optional<ReceivedWrite>> pending_writes_;

        // Reports whether any central is subscribed.
        winrt::fire_and_forget OnSubscribersChanged(
            GattLocalCharacteristic const& characteristic,
            winrt::Windows::Foundation::IInspectable const& args);

        // Follows the MTU of a central's session from the first time it reads,
        // writes or subscribes. Called from any thread.
        winrt::fire_and_forget TrackSession(GattSession session);
        winrt::fire_and_forget PublishMtuAsync(int mtu);
        winrt::fire_and_forget ForgetSessionAsync(winrt::hstring id);

        // Stops following every session. UI thread.
        void ForgetSessions();

        struct TrackedSession {
            GattSession session{ nullptr };
            winrt::event_token pdu_token{};
            winrt::event_token status_token{};
        };
        // Keyed by the central's device id. UI thread.
        std::map<winrt::hstring, TrackedSession> tracked_sessions_;

        std::unique_ptr<flutter::EventSink<flutter::EncodableValue>> data_received_sink_;
        std::unique_ptr<flutter::EventSink<flutter::EncodableValue>> mtu_changed_sink_;
        std::unique_ptr<flutter::EventSink<flutter::EncodableValue>> subscription_sink_;

        GattServiceProvider gatt_provider_{ nullptr };

        // The characteristics being served. A vector rather than a map, since
        // there are only ever a handful and winrt::guid needs no ordering here.
        std::vector<ServedCharacteristic> gatt_characteristics_;
        std::mutex gatt_characteristics_mutex_;

        // Whether the service is on air. Tracked here rather than read back from
        // the provider, which goes on reporting Started after a StopAdvertising
        // and whose AdvertisementStatusChanged arrives out of order.
        bool gatt_advertising_ = false;

        // The service to serve, kept so that a start() held back while the radio
        // was down still brings it up once the radio comes on.
        struct GattRequest {
            winrt::guid service_uuid;
            std::vector<GattCharacteristicRequest> characteristics;
        };
        std::optional<GattRequest> gatt_request_;

        // Identifies the service a start still in flight is building, so that one
        // finishing after a stop does not bring the service back up.
        uint32_t gatt_token_ = 0;

        std::unique_ptr<flutter::EventSink<flutter::EncodableValue>> state_changed_sink_;

        Radio bluetoothRadio{ nullptr };
        winrt::event_token radioStateChangedToken;
        winrt::fire_and_forget OnRadioStateChanged(Radio sender, IInspectable args);

        BluetoothLEAdvertisementPublisher bluetoothLEPublisher{ nullptr };
        winrt::event_token bluetoothLEPublisherStatusChangedToken;
        winrt::fire_and_forget BluetoothLEPublisher_StatusChanged(BluetoothLEAdvertisementPublisher sender, BluetoothLEAdvertisementPublisherStatusChangedEventArgs args);

        // For dispatching to platform thread
        winrt::apartment_context ui_thread_;

        // Publishes a state on the state change stream unless it is the one already
        // reported, and remembers it for a listener attaching later. Must be called
        // on the UI thread.
        void PublishState(PeripheralState state);

        // Hands the current state to a listener that just attached.
        void SendCurrentState();

        // Hands the current subscriptions to a listener that just attached, since a
        // central may have subscribed before Dart listened.
        void SendCurrentSubscriptions();

        // The state a Bluetooth radio in this state puts the peripheral in.
        PeripheralState StateOf(RadioState radio_state) const;

        // The state the radio is in now, or unsupported when it cannot be read.
        PeripheralState CurrentState() const;

        // Issues an advertisement held back while the radio was down, reporting
        // whether it went out; the publisher reports the resulting state itself.
        bool StartPendingAdvertisement();

        // Runs work that needs the radio, once InitializeAsync has looked it up.
        // A call arriving before that would read a null radio and report the
        // peripheral role missing when it is only late, the way start() is held
        // back rather than dropped.
        void WhenRadioReady(std::function<void()> work);

        // Looks the radio up again when none was found, without waiting on it.
        void LookUpMissingRadio();

        // Starts the countdown that ends the advertisement just started, if the
        // settings asked for one.
        void ArmAdvertiseTimeout();
        winrt::fire_and_forget StopAfterTimeout(std::chrono::milliseconds timeout, uint32_t token);

        // Starts the advertisement the publisher is holding, reporting the state it
        // leaves the peripheral in. With nothing for the publisher to carry it only
        // arms the timeout, the GATT service being what is on air.
        BluetoothPeripheralState StartAdvertising();

        using SharedResult =
            std::shared_ptr<std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>>>;

        // Answers a start once StartAdvertising has run: straight away, unless
        // the publisher was started, which is answered once it reports Started
        // or Aborted, or after kStartTimeout, the way Android and Apple wait.
        void AnswerStart(SharedResult result, BluetoothPeripheralState state);

        // Answers the start waiting on the publisher, if there is one, and
        // reports whether there was.
        bool AnswerWaitingStart(
            const std::function<void(flutter::MethodResult<flutter::EncodableValue>&)>& answer);
        winrt::fire_and_forget TimeOutWaitingStart(uint32_t id);
        static std::string DescribeBluetoothError(BluetoothError error);

        static constexpr std::chrono::milliseconds kStartTimeout{ 3000 };

        // The start waiting on the publisher, and which wait its timeout is for.
        SharedResult waiting_start_;
        uint32_t waiting_start_id_ = 0;

        PeripheralState peripheral_state_{ PeripheralState::Unknown };

        // Set when start() is called before the radio is up, so that the
        // advertisement can be issued once it comes on rather than being dropped.
        bool advertisement_pending_ = false;

        // Whether InitializeAsync has finished. Both this and the queue are only
        // touched on the UI thread, so neither needs a lock.
        bool radio_looked_up_ = false;
        std::vector<std::function<void()>> waiting_on_radio_;

        // Whether the publisher has a payload to carry. False when the GATT
        // service is the only thing being advertised.
        bool advertisement_has_payload_ = false;

        // How long the advertisement runs for, or zero to leave it up.
        std::chrono::milliseconds advertise_timeout_{ 0 };

        // Identifies the advertisement a pending timeout belongs to.
        uint32_t advertisement_token_ = 0;

        // Cleared when the plugin is destroyed, so that a coroutine resuming after
        // the fact does not touch it.
        std::shared_ptr<std::atomic_bool> alive_ = std::make_shared<std::atomic_bool>(true);

        // Async helper for enabling Bluetooth
        winrt::fire_and_forget EnableBluetoothAsync(std::shared_ptr<std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>>> result);

        // Whether the default adapter supports the Bluetooth 5 extended
        // advertising format.
        winrt::fire_and_forget IsExtendedAdvertisingSupportedAsync(std::shared_ptr<std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>>> result);

        // Reads the location permission without asking for it.
        bool HasLocationConsent() const;

        // Async helper for requesting location permission, which prompts.
        winrt::fire_and_forget RequestLocationPermissionAsync(std::shared_ptr<std::unique_ptr<flutter::MethodResult<flutter::EncodableValue>>> result);
    };

}  // namespace flutter_ble_peripheral

#endif  // FLUTTER_PLUGIN_FLUTTER_BLE_PERIPHERAL_PLUGIN_H_
