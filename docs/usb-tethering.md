# USB tethering: why it can fail, and what to do

opencamo needs an IP path to the phone's HTTP server. Wi-Fi, USB tethering and `adb forward` all
provide one; only tethering depends on the phone's ROM getting its USB data plane right. This page
records what that layer looks like and how to tell a host-side problem from a phone-side one.

```
┌────────────┐    USB gadget (RNDIS)     ┌────────────┐
│ phone      │ ◄───────────────────────► │ computer   │
│ rndis0     │   Ethernet frames         │ enp…/usb0  │
└────────────┘                           └────────────┘
      │ Tethering service: DHCP server, NAT, packet filter
      ▼
   upstream data connection  ←  dumpsys tethering → activeDataSubId
```

Host ↔ phone traffic needs three things: the USB Ethernet link forwarding frames, both ends in the
same subnet, and Android's tethering filter allowing traffic on that interface.

## Order of checks

```sh
ip -4 -o addr show                         # host: address of the USB NIC?
ip route get 192.168.42.129                # host: which interface would carry it?
ping -c2 <phone-tether-ip>                 # host: is the link alive?
ip neigh show dev <usb-nic>                # host: MAC resolved, or INCOMPLETE?
adb shell ip -4 -o addr show rndis0        # phone: its tether address/subnet
adb shell ip neigh                         # phone: does it see the host?
adb shell dumpsys tethering | grep -E 'activeDataSubId|TetheredState'
```

## The three failure modes, in order of subtlety

1. **Stale host profile (fixable).** NetworkManager can keep a profile for the USB NIC with
   `ipv4.method=shared` and a fixed address from a previous phone, e.g. `172.16.42.2/24`, while the
   current phone hands out `192.168.157.x`. The host then acts as a DHCP *server* on that link and
   never joins the phone's subnet.

   ```sh
   nmcli connection show "Wired connection 1" | grep -E 'ipv4.method|ipv4.addresses'
   nmcli connection modify "Wired connection 1" ipv4.method auto ipv4.addresses ""
   nmcli connection up "Wired connection 1"
   ```

2. **Same subnet, but ARP fails both ways (phone side).** This is decisive: ARP needs no IP
   configuration, no routing and no NAT, so if it cannot cross, the frame path is broken and nothing
   above layer 2 can work.

   ```
   host:  ip neigh  → 192.168.157.101 INCOMPLETE
   phone: ip neigh  → 192.168.157.2   FAILED
   host:  ping      → 100% packet loss
   ```

3. **No upstream data (`activeDataSubId: -1`).** The RNDIS function is bound and `rndis0` reports
   `TetheredState`, but there is no data subscription, and OEM ROMs (observed on the HONOR
   MTN-NX3) only program the tethering packet filter once an upstream exists. The interface looks
   up on both ends and passes nothing.

## Why `adb forward` still works on the same cable

adb is a different USB function (bulk endpoints handled by `adbd`), independent of RNDIS and of the
tethering service:

```sh
adb forward tcp:47777 tcp:47777
curl http://127.0.0.1:47777/v1/ping      # pong
```

The desktop's **USB (adb)** button (or `opencamo-desktop --usb`) does this, verifies the port and
removes the forward on *Disconnect*.

## If you want to retry tethering

1. Enable mobile data so `activeDataSubId` is valid, then toggle USB tethering off/on with the
   cable connected.
2. Re-check `ip neigh show dev <usb-nic>` — it must resolve (a MAC address, not `INCOMPLETE`).
3. Both ends must share the subnet: the phone prints its tether address (e.g.
   `http://192.168.157.101:47777  (USB)`); the computer must have an address in the same /24.

Nothing in opencamo has to change for tethering to work: the server binds `0.0.0.0:47777`, the app
lists every interface address with its transport, and discovery scans every local /24, so a
tethered phone is found as soon as the link actually passes traffic.
