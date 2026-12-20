use std::net::IpAddr;

fn is_virtual_interface_name(name: &str) -> bool {
    let lower = name.to_lowercase();
    lower.contains("radmin")
        || lower.contains("vpn")
        || lower.contains("tap")
        || lower.contains("tun")
        || lower.contains("virtual")
        || lower.contains("vethernet")
        || lower.contains("wsl")
        || lower.contains("hyper-v")
        || lower.contains("vmware")
        || lower.contains("vbox")
        || lower.contains("docker")
        || lower.contains("tailscale")
        || lower.contains("zerotier")
        || lower.contains("wireguard")
        || lower.contains("clash")
        || lower.contains("mihomo")
        || lower.contains("sing-box")
        || lower.contains("loopback")
}

/// 为真实物理网卡计算优先级（数值越小越优先：Wi-Fi/WLAN > 以太网 > 其他私有网段）
fn interface_priority(name: &str, octets: [u8; 4]) -> u8 {
    let lower = name.to_lowercase();
    if lower.contains("wi-fi") || lower.contains("wifi") || lower.contains("wlan") || lower.contains("无线") {
        return 0;
    }
    if lower.contains("ethernet") || lower.contains("以太网") || lower.contains("lan") {
        // 192.168 / 10.x 常见局域网比孤立 172.x 更靠前
        if octets[0] == 192 || octets[0] == 10 {
            return 1;
        }
        return 2;
    }
    if octets[0] == 192 && octets[1] == 168 {
        return 3;
    }
    if octets[0] == 10 {
        return 4;
    }
    5
}

pub fn get_local_lan_ips() -> Vec<String> {
    let mut scored: Vec<(u8, String)> = Vec::new();
    if let Ok(interfaces) = if_addrs::get_if_addrs() {
        for iface in interfaces {
            if iface.is_loopback() || is_virtual_interface_name(&iface.name) {
                continue;
            }

            if let IpAddr::V4(ipv4) = iface.ip() {
                let octets = ipv4.octets();
                // 排除 loopback、链路本地、CGNAT(100.64/10 如 Tailscale) 与 Radmin(26.x)
                if octets[0] == 127
                    || (octets[0] == 169 && octets[1] == 254)
                    || octets[0] == 26
                    || (octets[0] == 100 && (64..=127).contains(&octets[1]))
                {
                    continue;
                }
                let is_private = octets[0] == 10
                    || (octets[0] == 172 && (16..=31).contains(&octets[1]))
                    || (octets[0] == 192 && octets[1] == 168);

                if is_private {
                    let ip_str = ipv4.to_string();
                    if !scored.iter().any(|(_, existing)| existing == &ip_str) {
                        let prio = interface_priority(&iface.name, octets);
                        scored.push((prio, ip_str));
                    }
                }
            }
        }
    }

    scored.sort_by_key(|(prio, _)| *prio);
    let mut ips: Vec<String> = scored.into_iter().map(|(_, ip)| ip).collect();

    if ips.is_empty() {
        if let Ok(socket) = std::net::UdpSocket::bind("0.0.0.0:0") {
            if socket.connect("8.8.8.8:80").is_ok() {
                if let Ok(local_addr) = socket.local_addr() {
                    let ip_str = local_addr.ip().to_string();
                    if !ip_str.starts_with("127.") && !ip_str.starts_with("26.") {
                        ips.push(ip_str);
                    }
                }
            }
        }
    }

    ips
}

pub fn get_broadcast_addresses() -> Vec<String> {
    let mut addrs = Vec::new();
    if let Ok(interfaces) = if_addrs::get_if_addrs() {
        for iface in interfaces {
            if iface.is_loopback() || is_virtual_interface_name(&iface.name) {
                continue;
            }
            if let if_addrs::IfAddr::V4(ref ifv4) = iface.addr {
                let octets = ifv4.ip.octets();
                if octets[0] == 127
                    || (octets[0] == 169 && octets[1] == 254)
                    || octets[0] == 26
                    || (octets[0] == 100 && (64..=127).contains(&octets[1]))
                {
                    continue;
                }
                if let Some(bcast) = ifv4.broadcast {
                    let bcast_str = bcast.to_string();
                    if !addrs.contains(&bcast_str) {
                        addrs.push(bcast_str);
                    }
                }
            }
        }
    }
    if !addrs.contains(&"255.255.255.255".to_string()) {
        addrs.push("255.255.255.255".to_string());
    }
    addrs
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn filters_wsl_and_vpn_interfaces_case_insensitively() {
        assert!(is_virtual_interface_name("vEthernet (WSL (Hyper-V firewall))"));
        assert!(is_virtual_interface_name("Radmin VPN"));
        assert!(is_virtual_interface_name("Tailscale"));
        assert!(!is_virtual_interface_name("WLAN"));
        assert!(!is_virtual_interface_name("以太网 5"));
    }

    #[test]
    fn prefers_wlan_over_ethernet() {
        assert!(interface_priority("WLAN", [10, 0, 0, 10]) < interface_priority("以太网 5", [172, 16, 0, 20]));
    }
}
