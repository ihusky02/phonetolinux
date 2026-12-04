# PhoneToLinux (Android)

PhoneToLinux is a service that enables seamless connection and integration of an Android phone with a Linux desktop computer over a local network.

## Key Features
- **Notification Sync**: Forwarding notifications from the phone directly to the Linux desktop.
- **SMS & Calls**: Reading and sending SMS messages, notifications for incoming calls, and initiating calls from the computer.
- **File Sharing**: Direct access to files on the phone via a built-in WebDAV server.
- **Auto-Discovery**: Automatic discovery of devices on the local network (UDP).

---

## 💻 Companion App for Linux

> **Important:** To get full functionality, the companion application for **Linux** is required.

<a href="https://snapcraft.io/phonetolinuxdesktop">
  <img alt="Get it from the Snap Store" src="https://snapcraft.io/en/dark/install.svg" />
</a>

---

## Technical Documentation & Google Play Compliance
For detailed technical documentation and permission declarations for Google Play submission:
- [Google Play Permissions Justification](docs/GOOGLE_PLAY_PERMISSIONS_DECLARATION.md)
- [Technical Documentation](docs/TECHNICAL_DOCUMENTATION.md)

## Current Version
**V3.2.0**
- Added support for sending incoming call events to the desktop client.
- Improved foreground service stability on Android 14+.
