// SPDX-License-Identifier: MIT
pragma solidity ^0.8.24;

interface IEscrowLike {
    function settle(bytes32 msgId, bytes calldata receiptSig) external;
    function facts(bytes32 msgId, bytes calldata receiptSig) external view returns (uint8);
    function withdraw() external;
}

/// Test-only recipients. A receipt must be signed by the recipient's key, so the tests place this code at an
/// address that also has a key (hardhat_setCode on a signer; on a live chain: an EIP-7702 account).

/// Refuses money until opened.
contract ClosedRecipient {
    bool public open;
    function setOpen(bool o) external { open = o; }
    function pull(IEscrowLike esc) external { esc.withdraw(); }
    receive() external payable { require(open, "closed"); }
}

/// Needs more gas to receive than the escrow's push gives (four fresh storage writes).
contract HungryRecipient {
    uint256[4] public sink;
    function pull(IEscrowLike esc) external { esc.withdraw(); }
    receive() external payable { for (uint256 i; i < 4; i++) sink[i] = block.number + i; }
}

/// While it is being paid, replays the winning settle() on the same message.
/// Configuration lives in immutables (in the code), so it survives being copied to the recipient's address.
contract ReentrantRecipient {
    IEscrowLike internal immutable esc;
    bytes32 internal immutable msgId;
    bytes32 internal immutable r;
    bytes32 internal immutable s;
    uint8 internal immutable v;

    event Reentered(uint8 factsSeen, bool settledAgain, uint256 gasGiven);

    constructor(IEscrowLike _esc, bytes32 _msgId, bytes32 _r, bytes32 _s, uint8 _v) {
        esc = _esc; msgId = _msgId; r = _r; s = _s; v = _v;
    }

    receive() external payable {
        uint256 g = gasleft();
        uint8 seen = esc.facts(msgId, "");                                   // what the escrow says mid-payment
        (bool again,) = address(esc).call{gas: gasleft() - 4000}(
            abi.encodeCall(IEscrowLike.settle, (msgId, abi.encodePacked(r, s, v))));
        emit Reentered(seen, again, g);
    }
}
