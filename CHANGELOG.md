# Changelog

## [3.2.2](https://github.com/juliansteenbakker/flutter_ble_peripheral/compare/v3.2.1...v3.2.2) (2026-12-11)


### Bug Fixes

* **windows:** send the current subscriptions to a new listener ([#417](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/417)) ([b74eba3](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/b74eba3a21660b5e458dc12f3cca9ad46b193cfc))

## [3.2.1](https://github.com/juliansteenbakker/flutter_ble_peripheral/compare/v3.2.0...v3.2.1) (2026-12-11)


### Bug Fixes

* **android:** advertise connectable when serving a GATT service ([#383](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/383)) ([2899b3d](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/2899b3dab5737dd81e0801933e3889f2bc6e1e45))
* **android:** answer a start replaced by a newer start or a stop ([#377](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/377)) ([53685de](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/53685dea18868a47ea4d770b0b1744ecf0a0e8ff))
* **android:** handle a malformed characteristic uuid like the other platforms ([#378](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/378)) ([68cc532](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/68cc5326c9a46ae59a3d9c0e368f3a27d5e7dd03))
* **android:** keep advertising state on resume and report the real state on stop ([#370](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/370)) ([b21d440](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/b21d440d6b8a0b90a63cae7b50b75e31d3c83f74))
* **android:** keep state, queues and replayed events right around disconnects and failed starts ([#390](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/390)) ([ac8a4a0](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/ac8a4a0418f627122ec1a87f4354b61c3cb11a64))
* **android:** keep the notification queue moving across disconnects and rejections ([#381](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/381)) ([2eac9c0](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/2eac9c0dbb7c3f69d17593e8507ae07355d5d258))
* **android:** keep waiting on dialogs through a configuration change ([#376](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/376)) ([5d4d468](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/5d4d468ce3d6069a445ce48bad3d120212f2bb54))
* **android:** reject a payload larger than the subscribed centrals' mtu allows ([#389](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/389)) ([3014d57](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/3014d57cdb517d21224b741f53c788312d82cfdb))
* **android:** replace the served GATT service on a new start ([#373](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/373)) ([894fade](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/894fade5c9dbcf99925e1cebe9c5f83592e0636e))
* **android:** report idle when an advertisement runs out ([#371](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/371)) ([ddaf801](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/ddaf801f8846e10b3f1d1dc09df8a78370a3fb18))
* **android:** report isSupported only for BLE advertising support ([#379](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/379)) ([d016eca](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/d016eca564cf99ac6d9b70074455502c0240e105))
* **android:** reset advertising state when Bluetooth turns off ([3af71f8](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/3af71f897c2505c75b898bc0854fa4252ec94cbe))
* **android:** return false from enableBluetooth without asking on Android 13+ ([#382](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/382)) ([ed6c36e](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/ed6c36e8114c938135f1c572b812671aed8704e0))
* **android:** send indications to centrals that enabled indications ([#380](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/380)) ([5d80d79](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/5d80d793de6a9392f0e1c2fa47a33927a5e9b2a8))
* **android:** stop a start from hanging when Android never answers ([#344](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/344)) ([0e987fb](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/0e987fb7a37279fe1409fecb21a06a03aabb74e1))
* **android:** stop advertising and the GATT server when the engine detaches ([#375](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/375)) ([21f2523](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/21f2523bbbc8b186618a4d0b3e1b051fcee367d3))
* **apple:** answer a write batch once and assemble long writes ([#372](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/372)) ([08f2c28](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/08f2c28280def616c8ee3029a53c9e345637d1fb))
* **apple:** answer reads on a readable characteristic before anything was sent ([#374](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/374)) ([6f77cac](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/6f77cac0b46cf6d080814c08b3bd43b792c35fc4))
* **apple:** deprecate the advertising keys Core Bluetooth ignores ([#386](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/386)) ([0d76435](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/0d76435870c1c240749191e14e1ea96a7bc16c69))
* **apple:** forget the served service when Bluetooth turns off ([#349](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/349)) ([a58880f](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/a58880f0af183303fc65d65ea00958d8e0b349a0))
* **apple:** keep subscriptions in step with the served service ([#388](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/388)) ([262fa2b](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/262fa2b738b0d5e946987a2428199d75f4e98451))
* **apple:** refuse a notification longer than a subscribed central takes ([#385](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/385)) ([7f6f9b2](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/7f6f9b2ca347147fce5bf357f9cb6dc5d4ce3a11))
* **apple:** reject non-ASCII hex digits in uuids ([#384](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/384)) ([84bc005](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/84bc005292924b257d91dcc40f89c63e265f856d))
* **apple:** report a failed start instead of returning ready ([#350](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/350)) ([5a700b2](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/5a700b2f83f97fb1f13656a2930d460fe893729e))
* **apple:** stop serving a second copy of the service after Bluetooth restarts ([#413](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/413)) ([3a534b5](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/3a534b5fba3b99fadcbd48739793d5d8198c29f8))
* share each event channel between its streams and replay state to late listeners ([#387](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/387)) ([9312e89](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/9312e896532e210767c3843da819d8629b3579fa))
* **windows:** answer start once the publisher has started ([#395](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/395)) ([2cf32a2](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/2cf32a20f7703bd11982be20838b8e4629996aca))
* **windows:** apply the current subscribers rather than a snapshot ([#406](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/406)) ([7b0bf40](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/7b0bf409d5074ef27d7bb4409b79ac8d616ed29b))
* **windows:** catch the WinRT calls left outside try in the method handler ([#407](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/407)) ([c5cc313](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/c5cc31382e1acb7f9e13d6656a4a944ec7e60cae))
* **windows:** check the notification before sendData reports success ([#408](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/408)) ([854334b](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/854334bc7e62c7482e798687b2e75a0747c1e6d8))
* **windows:** drop the GATT service when Bluetooth turns off ([#393](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/393)) ([505e37f](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/505e37f2b73e82f7420c53bc92d86a73e317a735))
* **windows:** give up on a GATT service Windows does not finish building ([#396](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/396)) ([5811fd9](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/5811fd9db894b3b3dab68a78d12cc3ba54e879eb))
* **windows:** hand writes to Dart in the order they arrived ([#399](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/399)) ([9416018](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/9416018420c590cc91e6aba370e53d46054efcba))
* **windows:** keep a throwing GATT callback from ending the process ([#348](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/348)) ([5c16164](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/5c161643f799d7c26c9530b81568e8ba92b3367e))
* **windows:** keep the connected state right around the advertising timeout ([#401](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/401)) ([6fb7d92](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/6fb7d92619217ceb13c94d3104ccc28570b7fe97))
* **windows:** keep the remaining async callbacks from ending the process ([#394](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/394)) ([e08ff43](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/e08ff435cfa7eb65336b47a617de77d953438a14))
* **windows:** pick up a Bluetooth adapter that appears after launch ([#392](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/392)) ([5d5a117](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/5d5a1170d724636451324ddda272433c2bc9b365))
* **windows:** read every location switch in hasLocationPermission ([#409](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/409)) ([9680aa1](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/9680aa1e565428b5635cd0e4a611c85e70ce710f))
* **windows:** replace the running advertisement on a new start ([#391](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/391)) ([8abc719](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/8abc7194642f2850e04f063c05eadd44c9d37579))
* **windows:** report the MTU from each central's session ([#405](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/405)) ([6243512](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/6243512560fa799a75515cd0713e489b9f9db07b))
* **windows:** report the radio state after a failed held-back start or a stop ([#404](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/404)) ([ba6b476](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/ba6b476426e4103852d6c8c16bcc67cc1fe59d71))
* **windows:** reset publisher settings a start does not give ([#398](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/398)) ([cdc015d](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/cdc015d6e675a4a352b395d1481f7e75edf92e5e))
* **windows:** stop touching the plugin after it is destroyed ([#400](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/400)) ([b15bc92](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/b15bc9285d8b34c8362501e3483bbe80e306a57f))
* **windows:** validate a start before touching the running advertisement ([#403](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/403)) ([1531ae8](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/1531ae8be34cb0b71109611c1aec85b8ce620662))
* **windows:** wait for the radio lookup before start ([#397](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/397)) ([0f3c666](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/0f3c666319efa0bd6454b012e1ec2f6609777924))

## [3.2.0](https://github.com/juliansteenbakker/flutter_ble_peripheral/compare/v3.1.0...v3.2.0) (2026-11-03)


### Features

* **windows:** detect and turn off the sharing features that starve advertising ([#340](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/340)) ([67c41ee](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/67c41eeff354ec106c98c9316de3f1868cbdc0f0))


### Bug Fixes

* restrict build_runner target sources to lib ([#339](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/339)) ([179fdeb](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/179fdeb7385d263f5a460e989f816c261e8d7297))


### Dependencies

* bump very_good_analysis from 10.3.0 to 11.0.0 ([#330](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/330)) ([a47bfa6](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/a47bfa6c1220457d04fcefd7da94d78fd3936b60))

## [3.1.0](https://github.com/juliansteenbakker/flutter_ble_peripheral/compare/v3.0.0...v3.1.0) (2026-09-03)


### Features

* **android:** start advertising without an activity attached ([#326](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/326)) ([51421d0](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/51421d073937afd8d6b59e47b6dc262eeabf340e))
* **apple:** restore the advertisement after a background relaunch ([#322](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/322)) ([ba77bc6](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/ba77bc6b62ce4c9b3f58cbeb40d3b05879562bc8))
* serve several characteristics from one gatt service ([#324](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/324)) ([d002e51](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/d002e51542cac4c21b443b28b4b61502a29c1b5b))


### Bug Fixes

* **android:** accept short uuids for the gatt service and characteristics ([#323](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/323)) ([a0c2917](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/a0c2917b5cefc0aa9e597046ecb98f1ef570487f))
* **windows:** answer a read on a characteristic that does not notify ([#328](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/328)) ([46585ba](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/46585ba8ab9f75815bf43126edcc4cdf1d7fae43))

## [3.0.0](https://github.com/juliansteenbakker/flutter_ble_peripheral/compare/v2.1.1...v3.0.0) (2026-09-02)


### ⚠ BREAKING CHANGES

Advertising was split into a shared core plus one settings object per platform, so a
call site no longer mixes fields that only one platform honours with fields every
platform honours. The README has the full before/after.

* `AdvertiseData` is removed. Use `AdvertiseDataCore` for the cross-platform fields or `AndroidAdvertiseData` for the Android-only ones, and `includeTxPowerLevel` in place of `includePowerLevel` ([#301](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/301), [#314](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/314))
* `start(advertiseSettings:)`, `start(advertiseSetParameters:)`, `start(advertiseResponseData:)`, `start(advertisePeriodicData:)` and `start(periodicAdvertiseSettings:)` are removed. Pass `start(androidSettings: AndroidAdvertiseSettings(...))`, which holds all five; `advertisePeriodicData` is `periodicAdvertiseData` there. `DarwinAdvertiseSettings` and `WindowsAdvertiseSettings` are the equivalents for the other platforms ([#301](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/301))
* `AdvertiseSettings.advertiseSet` is removed. Passing `AndroidAdvertiseSettings.advertiseSetParameters` selects the extended advertising API, and is now mutually exclusive with `advertiseSettings`, where 2.x took both and let `advertiseSet` pick ([#301](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/301))
* `PermissionState` is removed. Use `PeripheralBluetoothState`, which covers the same permission cases plus the adapter states. There is deliberately no alias: the two declare their entries in a different order and the values cross the platform channel by ordinal, so mapping the old values across by index would give the wrong state rather than a compile error ([#301](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/301))
* `BluetoothPeripheralState` is renamed to `PeripheralBluetoothState`, so this package and `flutter_ble_central` no longer declare colliding type names. The old name stays as a deprecated alias in 3.0 and is removed in the next breaking release ([#316](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/316))
* `AdvertiseSettings` defaults changed: `timeout` is `0`, meaning no timeout, instead of `400`, and `txPowerLevel` is `advertiseTxPowerHigh` instead of `advertiseTxPowerLow` ([#301](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/301))
* `AdvertiseSetParameters.anonymous` is a `bool?`, not an `int?` ([#289](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/289))
* `PeripheralState` carries `locationServicesDisabled` again, which shifts the index of every entry after it. Switch on the values, not on `.values[i]` ([#301](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/301))
* The files under `lib/src` moved into `core/` and `platform/<platform>/`. Only a direct `package:flutter_ble_peripheral/src/...` import breaks; everything is still exported from `package:flutter_ble_peripheral/flutter_ble_peripheral.dart` ([#301](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/301))

### Features

* add a gatt server with tx and rx characteristics ([#260](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/260)) ([bea5601](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/bea560131bbd239e04223097454f265c62ffbef1))
* **windows:** serve a gatt server with tx and rx characteristics ([#302](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/302)) ([fe76ede](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/fe76ede0fc704a57ffc1aed5141048c871553b41))
* split the advertising api into core and per-platform settings ([#301](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/301)) ([b88abee](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/b88abeef44a4362a899688cb37875f08c90e4364))
* remove the deprecated AdvertiseData ([#314](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/314)) ([26fcfdb](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/26fcfdb0f72f5e89bdc3b8ccfdf486d1af692076))
* keep the old state name as a deprecated alias ([#316](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/316)) ([dc3c389](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/dc3c3894e6e8e359f306eacb3dbb3a7dc45cdad9))
* honour the advertise timeout on windows ([#299](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/299)) ([0260ef8](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/0260ef8229ee1abfaa2bf688f39293d4e6b2852e))
* add the peripheral half of the interop harness ([#308](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/308)) ([90e2e10](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/90e2e103e5db9547d5cc5129a7b7be065b5d8a01))
* rebuild the example app and add pong over the gatt link ([#311](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/311)) ([67cdff0](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/67cdff04fc9e2da4cc132227b0013e6095002290))


### Bug Fixes

* android service uuids not broadcasting ([#285](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/285)) ([b107d15](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/b107d153ddbbf0b991c720ebc6b88f42605ee888))
* apply tx power flags and send periodic advertise data on android ([#293](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/293)) ([079274c](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/079274c78151af6ce8d660f8375319bc228d0700))
* read advertise byte payloads without casting to ByteArray ([#287](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/287)) ([4832965](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/4832965d94a1e1b6bebba7c6635c98977443ddb4))
* send the android advertising results from the main thread ([#300](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/300)) ([776aa4a](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/776aa4ad54e3d202712e3b9ab09f54570a61cbf1))
* set advertiseResponseData correctly on Android ([#269](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/269)) ([0e84738](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/0e847381c0a95ba398e4deebc73b9c51716ba321))
* **apple:** report peripheral support from core bluetooth, not beacon monitoring ([#309](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/309)) ([76e6405](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/76e6405fea00c27a271031f1a1f79766a928c870))
* **apple:** report the att mtu rather than the notification payload size ([#304](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/304)) ([adfa9d7](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/adfa9d7eeab012a911e85b2f5bc231d8d2f81ad9))
* validate service uuids and advertise once powered on, on apple ([#290](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/290)) ([3135668](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/313566812808f6bde4b0a4ea2813c83bf957ecf3))
* build the full advertisement payload on windows ([#297](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/297)) ([881ed5b](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/881ed5bda7c0cb34bf173ec49b9a9db6887d75a0))
* correct the windows state reporting and plugin teardown ([#298](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/298)) ([20b81c9](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/20b81c963a1377d208ed3f0e2e4b04bc0f730dad))
* **windows:** align the peripheral state values with the dart enum ([#303](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/303)) ([01e65aa](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/01e65aabdf08a1932e10d907d797ea43ee4c1a2e))
* **windows:** stop a failed radio read from taking the process down ([#307](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/307)) ([0c819cd](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/0c819cdb48bb5d3f2e89890ce6090a51bac4dd85))
* **windows:** wait for the radio lookup before answering isSupported ([#310](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/310)) ([16d8c3a](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/16d8c3a59a83f3fd10959e8fc135329d6e6fae78))
* keep isAdvertising true while a central is connected ([#305](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/305)) ([ffe46b4](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/ffe46b427066e2df17a88916ea09719afe20b860))
* only offer a local name where the platform broadcasts one ([#312](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/312)) ([11ea402](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/11ea4027d9bb67b1faaca743cadbb869031f5e1d))
* return the advertising state from start on every platform ([#292](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/292)) ([3f0be35](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/3f0be35a6e71d529ada092ca3728c4a1da4ac21b))
* return the converted map from Uint8ListMapStringConverter.toJson ([#295](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/295)) ([6473056](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/6473056589083b96654931d0cb465fadf4b5dd23))
* type AdvertiseSetParameters.anonymous as a bool ([#289](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/289)) ([612ec8d](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/612ec8d090f2dcf9d3c4e56b6f09098106e6c22f))
* **example:** defer link meter reports made while the tree is locked ([#313](https://github.com/juliansteenbakker/flutter_ble_peripheral/issues/313)) ([fab6ddc](https://github.com/juliansteenbakker/flutter_ble_peripheral/commit/fab6ddcb5a6c24402df3873d2589f2bca3525c2b))

## 2.1.1
### Fixes
- [Windows] Fixed crash when Bluetooth adapter is not present or Bluetooth is disabled
- [Windows] Added comprehensive exception handling throughout the plugin to prevent crashes from WinRT API failures
- [Windows] Fixed initial state reporting to correctly show `unsupported` when no Bluetooth adapter is available
- [Windows] Fixed potential crash from type mismatches in method call arguments

## 2.1.0
### New Features
- [iOS/macOS] Added `isBluetoothOn` to check Bluetooth power state
- [iOS/macOS] Added `hasPermission` using `CBPeripheralManager.authorization` API
- [iOS/macOS] Added `requestPermission` support (returns current state, as permissions are implicit on Apple)
- [iOS/macOS] Added `openBluetoothSettings` that opens Bluetooth settings directly
- [Android] Added `isBluetoothOn` to check Bluetooth power state
- [Android] Added Bluetooth state change listener - UI now updates when Bluetooth is toggled while app is open
- [Dart] `hasPermission()` and `requestPermission()` now work on iOS/macOS (previously returned `unknown`)

### Improvements
- [iOS/macOS] `isSupported` now uses peripheral manager state instead of iBeacon check
- [iOS/macOS] Permission and Bluetooth state are now properly separated (permission can be checked regardless of power state)
- [Example] Complete redesign with Material 3 UI
- [Example] Added comprehensive startup checks for: BLE support, permissions, Bluetooth state
- [Example] Platform-specific permission dialogs (Apple shows Settings only, Android shows Grant button)
- [Example] Android permission dialog updates when permanently denied
- [Example] Bluetooth off dialog hides "Turn On" button on Apple (not supported)
- [Windows] Updated build configuration

### Fixes
- [iOS/macOS] `enableBluetooth` now properly returns `false` (not supported on Apple platforms)

## 2.0.1
Fixes naming issues

## 2.0.0
- [Android] Update java and minsdk to latest
- [Apple] Merge of ios and macos codebase
- Complete rewrite of permission system

## 1.2.6
- [Android] Fixes error on start broadcasting

## 1.2.5
- [Android] Added advertiseSet parameter to AdvertiseSettings to enable advertiseSet on Android o and higher devices.

## 1.2.4
- [iOS & macOS] Fixed an issue which caused the first advertisement not to be broadcast.

## 1.2.3
- [Android] Fixed requestPermission not working correctly.

## 1.2.2
- [Android] Fixed serviceUuid not working. (thanks @Shik1266 !)
- [Android] Updated compileSdk to 34.

## 1.2.1
- Fix build errors & crash on Windows
- Upgrade gradle to 8.1

## 1.2.0
Improvements:
- Added support for windows
- Updated bluetooth permissions system for Android, no need for permission handler anymore.
- Updated dependencies and several other small improvements.

## 1.1.1
Bugs fixed:
- Fixed an issue which caused the enableBluetooth function to reply twice.
- Fixed analyzer issues
- Upgraded dependencies

## 1.1.0
Upgraded android sdk to 33.
Added permission check on enableBluetooth function. 

## 1.0.0
Stable release including the changes noted in the beta releases.
This release also updates Android dependencies.

## 1.0.0-beta.2
Fixed macOS version not working

## 1.0.0-beta.1
BREAKING CHANGES:
You now define the data to be advertised using the AdvertiseData() constructor.
AdvertiseData is the only supported object in iOS. AdvertiseSettings and other objects are only
supported on Android.

NEW:
* You can now make use of the new startAdvertisingSet parameter on Android 26+

## 0.6.0
* Refactored large parts of the code for both Android & iOS.
* Upgraded Android to Android 12 permission system.
* Other minor improvements

## 0.5.0+1
Changes of 0.5.0 weren't visible on pub.dev

## 0.5.0
Added isSupported function to check if BLE advertising is supported by the device.

## 0.4.2
Fixed typo causing deviceName not to broadcast on iOS

## 0.4.1
Fixed bug on iOS which led to crash
Added local name to advertising in iOS
Updated Android dependencies

## 0.4.0
Added new options to AdvertiseData
Removed embedding V1 for Android

## 0.3.0
Upgraded to null-safety
Updated dependencies
Changed to pedantic

Bug fixes
* Fixed null-pointer when bluetooth adapter isn't found

## 0.2.0
Add support for MacOS

## 0.1.0
Fixed several parts for Android:
* Advertising local name
* Advertising Manufacturer Data
* Advertising Service Data

## 0.0.4
Fixed iOS advertising not working

## 0.0.3
Fixed callback on Android

## 0.0.2
Fixed flutter v2 embedding

## 0.0.1
Initial version of the library. This version includes:
* broadcasting a custom UUID
