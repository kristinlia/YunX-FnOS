package ed2k

const (
	// 默认服务器地址：只保留实测 TCP 可连通的节点（原列表里 4 个已停运）。
	// 实测时间 2026-12-03，源：gruk.org 的 server.met，逐个端口探活得出。
	defaultServerList = "85.17.116.222:6082,176.123.5.89:4725,213.141.198.207:4232,77.42.68.79:4232,212.95.35.240:4232,91.208.162.87:4232,91.208.162.182:4232,57.131.35.107:4232,85.121.5.137:4232"
	// 服务器列表：emule-security 在本网络被网关拦成 HTML（曾经的 OOM 元凶），改用可访问的 gruk.org。
	defaultServerMet  = "ed2k://|serverlist|http://www.gruk.org/server.met|/"
	defaultNodesDat   = "http://edk.peerates.net/nodes.dat"

	// 固定监听端口：0 表示不监听，等价 eMule LowID（只能外连，不能被连入），
	// 可用源直接少一半并且拿不到上传积分。改成固定端口后配合路由器端口映射即可拿 HighID。
	// TCP 4662 / UDP 4663 是 eMule 的通行默认值。
	defaultListenPort = 4662
	defaultUDPPort    = 4663
)

type config struct {
	ListenPort int    `json:"listenPort"`
	UDPPort    int    `json:"udpPort"`
	ServerAddr string `json:"serverAddr"`
	ServerMet  string `json:"serverMet"`
	NodesDat   string `json:"nodesDat"`
}
