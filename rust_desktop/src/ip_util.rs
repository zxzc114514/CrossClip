use std::net::IpAddr;

const TAILSCALE_PRIORITY: u8 = 10;

fn is_tailscale_interface_name(name: &str) -> bool {
    name.to_lowercase().contains("tailscale")
}

fn is_cgnat_ipv4(octets: [u8; 4]) -> bool {
    octets[0] == 100 && (64..=127).contains(&octets[1])
}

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

/// 评估单个 IPv4 接口是否可作为连接候选及其优先级（数值越小越优先）
fn classify_lan_ipv4(name: &str, is_loopback: bool, octets: [u8; 4]) -> Option<u8> {
    if is_loopback {
        return None;
    }
    // 排除 loopback 与链路本地
    if octets[0] == 127 || (octets[0] == 169 && octets[1] == 254) {
        return None;
    }
    // 单独识别 Tailscale 的 CGNAT(100.64/10) 地址并赋最低优先级，避免被虚拟网卡规则提前拦掉
    if is_tailscale_interface_name(name) {
        return if is_cgnat_ipv4(octets) {
            Some(TAILSCALE_PRIORITY)
        } else {
            None
        };
    }
    if is_virtual_interface_name(name) {
        return None;
    }
    // 非 Tailscale 接口继续排除 CGNAT(100.64/10) 与 Radmin(26.x)
    if octets[0] == 26 || is_cgnat_ipv4(octets) {
        return None;
    }
    let is_private = octets[0] == 10
        || (octets[0] == 172 && (16..=31).contains(&octets[1]))
        || (octets[0] == 192 && octets[1] == 168);

    if is_private {
        Some(interface_priority(name, octets))
    } else {
        None
    }
}

fn collect_sorted_lan_ips<I>(entries: I) -> Vec<String>
where
    I: IntoIterator<Item = (String, bool, IpAddr)>,
{
    let mut scored: Vec<(u8, String)> = Vec::new();
    for (name, is_loopback, ip) in entries {
        if let IpAddr::V4(ipv4) = ip {
            if let Some(prio) = classify_lan_ipv4(&name, is_loopback, ipv4.octets()) {
                let ip_str = ipv4.to_string();
                if !scored.iter().any(|(_, existing)| existing == &ip_str) {
                    scored.push((prio, ip_str));
                }
            }
        }
    }
    scored.sort_by_key(|(prio, _)| *prio);
    scored.into_iter().map(|(_, ip)| ip).collect()
}

pub fn get_local_lan_ips() -> Vec<String> {
    let mut ips = if let Ok(interfaces) = if_addrs::get_if_addrs() {
        collect_sorted_lan_ips(interfaces.into_iter().map(|iface| {
            let is_loopback = iface.is_loopback();
            let ip = iface.ip();
            (iface.name, is_loopback, ip)
        }))
    } else {
        Vec::new()
    };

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
                    || is_cgnat_ipv4(octets)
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
        assert!(interface_priority("WLAN", [10, 0, 0, 50]) < interface_priority("以太网 5", [172, 16, 0, 20]));
    }

    #[test]
    fn keeps_tailscale_cgnat_last_and_filters_other_virtual_or_cgnat() {
        let entries = vec![
            ("Tailscale Tunnel".to_string(), false, "100.100.42.7".parse().unwrap()),
            ("以太网 5".to_string(), false, "192.168.1.20".parse().unwrap()),
            ("WLAN".to_string(), false, "10.0.0.50".parse().unwrap()),
            ("vEthernet (WSL (Hyper-V firewall))".to_string(), false, "172.24.16.1".parse().unwrap()),
            ("Radmin VPN".to_string(), false, "26.10.20.30".parse().unwrap()),
            ("Clash".to_string(), false, "198.18.0.1".parse().unwrap()),
            ("Mihomo".to_string(), false, "100.64.1.2".parse().unwrap()),
            ("WLAN".to_string(), false, "100.64.0.10".parse().unwrap()),
            ("Tailscale".to_string(), false, "192.168.99.9".parse().unwrap()),
        ];

        assert_eq!(
            collect_sorted_lan_ips(entries),
            vec!["10.0.0.50", "192.168.1.20", "100.100.42.7"]
        );
        assert_eq!(classify_lan_ipv4("Tailscale", false, [100, 64, 0, 1]), Some(TAILSCALE_PRIORITY));
        assert_eq!(classify_lan_ipv4("Tailscale", false, [100, 127, 255, 254]), Some(TAILSCALE_PRIORITY));
        assert_eq!(classify_lan_ipv4("Tailscale", false, [100, 63, 0, 1]), None);
        assert_eq!(classify_lan_ipv4("Tailscale", false, [100, 128, 0, 1]), None);
        assert_eq!(classify_lan_ipv4("以太网", false, [100, 100, 42, 7]), None);
    }
}
