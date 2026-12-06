// SPDX-License-Identifier: MIT
pragma solidity ^0.8.24;

/// TapeOut processor (X Layer): eval is a view that runs a circuit's NAND netlist on packed input bits.
interface ITapeOutCircuits {
    function eval(uint256 id, bytes calldata inputs) external view returns (bytes memory);
    function netlist(uint256 id) external view returns (bytes memory);
}

/// Fishwire (Hop) v3: a relayed message that carries a real payment, over a phone mesh.
/// 1. While online, a sender tops up a deposit here.
/// 2. Offline, the sender signs a voucher (message, recipient, amount, fee, expiry). The message hops phone to phone;
///    every hop signs (msgId, previous holder, itself).
/// 3. The first phone with data (the gateway, last hop) calls post(): voucher and path are checked, amount + fee are
///    locked from the sender's deposit, and the message is published in the Posted event, which the recipient reads.
/// 4. The recipient signs a receipt; anyone submits it with settle(). A public TapeOut circuit decides from the facts
///    whether to pay the recipient and the path, pay the recipient and return the fee (delivered with no hops),
///    or refund amount + fee after expiry.
contract RelayEscrow {
    uint8 internal constant PAY_PATH = 1;
    uint8 internal constant DELIVERED_DIRECT = 2;
    uint8 internal constant REFUND = 4;

    uint256 public constant PROTOCOL_BPS = 1000;         // Hop takes 10% of a delivered fee
    uint256 public constant GATEWAY_BPS = 4000;          // of the relays' 90%, the last hop (the phone with data) takes 40%
    uint256 public constant MAX_HOPS = 8;
    uint256 public constant MAX_PAYLOAD = 2048;
    uint256 public constant WITHDRAW_DELAY = 6 hours;    // outstanding vouchers can still be posted meanwhile
    uint256 internal constant PUSH_GAS = 30_000;         // gas given to the recipient when the amount is pushed

    ITapeOutCircuits public immutable processor;
    uint256 public immutable circuitId;
    bytes32 public immutable netlistHash;
    address public immutable treasury;                   // receives the protocol cut, pulled by withdraw()

    struct Msg {
        address sender;
        address recipient;
        uint96 fee;
        uint64 expiry;
        bool settled;
        bool pathValid;
        bool distinct;
        bool voucherValid;
        uint96 amount;                                   // the payment carried to the recipient
        address[] hops;
    }

    mapping(bytes32 => Msg) internal msgs;
    mapping(address => uint256) public deposits;          // sender funds that vouchers can draw on
    mapping(address => uint256) public balances;          // relay earnings and released funds, pulled by withdraw()
    mapping(address => uint256) public withdrawAmount;
    mapping(address => uint256) public withdrawReadyAt;

    event Deposited(address indexed sender, uint256 amount, uint256 total);
    event WithdrawRequested(address indexed sender, uint256 amount, uint256 readyAt);
    event Posted(bytes32 indexed msgId, address indexed sender, address indexed recipient, uint256 amount, uint256 fee, uint64 expiry, bytes payload, address[] hops);
    event Settled(bytes32 indexed msgId, uint8 decision, uint8 facts);
    event Delivered(bytes32 indexed msgId, address indexed recipient, uint256 amount);
    event Paid(bytes32 indexed msgId, address indexed hop, uint256 amount);
    event Withdrawn(address indexed who, uint256 amount);
    event ProtocolFee(bytes32 indexed msgId, uint256 amount);

    error CircuitChanged();
    error RulesNotMet(uint8 facts, uint8 out);

    constructor(ITapeOutCircuits _processor, uint256 _circuitId, bytes32 _netlistHash, address _treasury) {
        require(keccak256(_processor.netlist(_circuitId)) == _netlistHash, "netlist hash");
        require(_treasury != address(0), "treasury");
        treasury = _treasury;
        processor = _processor;
        circuitId = _circuitId;
        netlistHash = _netlistHash;
    }

    // ---- deposits ----
    function deposit() external payable {
        deposits[msg.sender] += msg.value;
        emit Deposited(msg.sender, msg.value, deposits[msg.sender]);
    }

    function requestWithdraw(uint256 amount) external {
        withdrawAmount[msg.sender] = amount;
        withdrawReadyAt[msg.sender] = block.timestamp + WITHDRAW_DELAY;
        emit WithdrawRequested(msg.sender, amount, block.timestamp + WITHDRAW_DELAY);
    }

    function finishWithdraw() external {
        uint256 at = withdrawReadyAt[msg.sender];
        require(at != 0 && block.timestamp >= at, "not ready");
        uint256 amt = withdrawAmount[msg.sender];
        if (amt > deposits[msg.sender]) amt = deposits[msg.sender];
        deposits[msg.sender] -= amt;
        withdrawAmount[msg.sender] = 0;
        withdrawReadyAt[msg.sender] = 0;
        _send(msg.sender, amt);
    }

    function withdraw() external {
        uint256 amt = balances[msg.sender];
        balances[msg.sender] = 0;
        _send(msg.sender, amt);
    }

    // ---- digests (EIP-191 "\x19Ethereum Signed Message:\n32" over these) ----
    function voucherDigest(bytes32 msgId, address sender, address recipient, uint256 amount, uint256 fee, uint64 expiry, bytes calldata payload)
        public view returns (bytes32)
    {
        return keccak256(abi.encode(address(this), block.chainid, msgId, sender, recipient, amount, fee, expiry, keccak256(payload)));
    }

    function hopDigest(bytes32 msgId, address prev, address hop) public pure returns (bytes32) {
        return keccak256(abi.encode(msgId, prev, hop));
    }

    function receiptDigest(bytes32 msgId) public pure returns (bytes32) {
        return keccak256(abi.encode(msgId, "delivered"));
    }

    // ---- post: the gateway publishes the message and locks amount + fee ----
    function post(
        bytes32 msgId, address sender, address recipient, uint96 amount, uint96 fee, uint64 expiry,
        bytes calldata payload, bytes calldata senderSig, address[] calldata hops, bytes[] calldata hopSigs
    ) external {
        require(msgs[msgId].sender == address(0), "msgId used");
        require(sender != address(0) && recipient != address(0), "zero");
        require(payload.length <= MAX_PAYLOAD && hops.length <= MAX_HOPS && hops.length == hopSigs.length, "size");
        require(expiry > block.timestamp, "expired");
        // the gateway posts: the last hop, or the sender itself when it has data (no hops). Stops front-running.
        require(msg.sender == (hops.length == 0 ? sender : hops[hops.length - 1]), "not gateway");
        require(_signer(voucherDigest(msgId, sender, recipient, amount, fee, expiry, payload), senderSig) == sender, "voucher");
        uint256 locked = uint256(amount) + fee;
        require(deposits[sender] >= locked, "deposit");
        deposits[sender] -= locked;

        bool pathOk = true;
        bool distinct = true;
        address prev = sender;
        for (uint256 i; i < hops.length; i++) {
            address h = hops[i];
            if (_signer(hopDigest(msgId, prev, h), hopSigs[i]) != h) pathOk = false;
            if (h == sender || h == recipient || h == address(0)) distinct = false;
            for (uint256 j; j < i; j++) if (hops[j] == h) distinct = false;
            prev = h;
        }

        Msg storage m = msgs[msgId];
        m.sender = sender;
        m.recipient = recipient;
        m.fee = fee;
        m.expiry = expiry;
        m.pathValid = pathOk;
        m.distinct = distinct;
        m.voucherValid = true;
        m.amount = amount;
        m.hops = hops;
        emit Posted(msgId, sender, recipient, amount, fee, expiry, payload, hops);
    }

    // ---- settle: the circuit decides ----
    function facts(bytes32 msgId, bytes memory receiptSig) public view returns (uint8 f) {
        Msg storage m = msgs[msgId];
        bool receipt = receiptSig.length == 65 && m.recipient != address(0) && _signer(receiptDigest(msgId), receiptSig) == m.recipient;
        if (m.sender != address(0)) f |= 1;              // b0 locked
        if (!m.settled) f |= 2;                          // b1 notSettled
        if (receipt) f |= 4;                             // b2 receiptValid
        if (m.pathValid) f |= 8;                         // b3 pathValid
        if (m.distinct) f |= 16;                         // b4 distinct
        if (block.timestamp >= m.expiry) f |= 32;        // b5 expired
        if (m.hops.length > 0) f |= 64;                  // b6 pathNonEmpty
        if (m.voucherValid) f |= 128;                    // b7 voucherValid
    }

    function decide(uint8 f) public view returns (uint8) {
        if (keccak256(processor.netlist(circuitId)) != netlistHash) revert CircuitChanged();
        bytes memory o = processor.eval(circuitId, abi.encodePacked(f));
        return o.length == 0 ? 0 : uint8(o[0]);
    }

    /// Anyone may call. receiptSig may be empty for an expiry refund.
    /// The message is closed and every balance is final before any money leaves (checks, effects, interactions).
    function settle(bytes32 msgId, bytes calldata receiptSig) external {
        uint8 f = facts(msgId, receiptSig);
        uint8 out = decide(f);
        if (out != PAY_PATH && out != DELIVERED_DIRECT && out != REFUND) revert RulesNotMet(f, out);
        Msg storage m = msgs[msgId];
        m.settled = true;
        uint256 amount = m.amount;
        if (out == PAY_PATH) {
            uint256 n = m.hops.length;
            uint256 cut = uint256(m.fee) * PROTOCOL_BPS / 10000;
            _credit(msgId, treasury, cut);
            emit ProtocolFee(msgId, cut);
            uint256 fee = m.fee - cut;                   // the relays' share
            if (n == 1) {
                _credit(msgId, m.hops[0], fee);
            } else {
                uint256 each = (fee - fee * GATEWAY_BPS / 10000) / (n - 1);
                for (uint256 i; i < n - 1; i++) _credit(msgId, m.hops[i], each);
                _credit(msgId, m.hops[n - 1], fee - each * (n - 1)); // gateway: 40% plus rounding dust
            }
        } else if (out == DELIVERED_DIRECT) {
            deposits[m.sender] += m.fee;                 // no relay worked: the fee goes back
        } else {
            deposits[m.sender] += amount + m.fee;        // refund: nothing reaches the recipient
            amount = 0;
        }
        emit Settled(msgId, out, f);
        if (amount != 0) _deliver(msgId, m.recipient, amount);
    }

    function getMsg(bytes32 msgId) external view returns (Msg memory) { return msgs[msgId]; }

    // ---- internals ----
    function _credit(bytes32 msgId, address to, uint256 amt) internal {
        balances[to] += amt;
        emit Paid(msgId, to, amt);
    }

    /// Push the payment to the recipient. The only external call in settle(), and the last thing it does.
    /// A recipient that cannot take the push (reverts, or needs more than PUSH_GAS) is credited and pulls with withdraw().
    function _deliver(bytes32 msgId, address to, uint256 amt) internal {
        emit Delivered(msgId, to, amt);
        bool ok;
        assembly ("memory-safe") { ok := call(PUSH_GAS, to, amt, 0, 0, 0, 0) } // return data is not copied
        if (!ok) balances[to] += amt;
    }

    function _send(address to, uint256 amt) internal {
        (bool ok,) = to.call{value: amt}("");
        require(ok, "send");
        emit Withdrawn(to, amt);
    }

    function _signer(bytes32 digest, bytes memory sig) internal pure returns (address) {
        if (sig.length != 65) return address(0);
        bytes32 r; bytes32 s; uint8 v;
        assembly ("memory-safe") { r := mload(add(sig, 32)) s := mload(add(sig, 64)) v := byte(0, mload(add(sig, 96))) }
        if (v < 27) v += 27;
        if (uint256(s) > 0x7FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF5D576E7357A4501DDFE92F46681B20A0) return address(0);
        bytes32 eth = keccak256(abi.encodePacked("\x19Ethereum Signed Message:\n32", digest));
        return ecrecover(eth, v, r, s);
    }
}
