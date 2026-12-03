#pragma once

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef enum OpenDriveDeviceType {
    OPENDRIVE_DEVICE_UNKNOWN = 0,
    OPENDRIVE_DEVICE_IOS = 1,
    OPENDRIVE_DEVICE_ANDROID = 2,
} OpenDriveDeviceType;

typedef enum OpenDriveTransportKind {
    OPENDRIVE_TRANSPORT_USB = 1,
    OPENDRIVE_TRANSPORT_BLUETOOTH = 2,
    OPENDRIVE_TRANSPORT_WIFI_DIRECT = 3,
    OPENDRIVE_TRANSPORT_WIFI_TCP = 4,
} OpenDriveTransportKind;

#ifdef __cplusplus
}
#endif
