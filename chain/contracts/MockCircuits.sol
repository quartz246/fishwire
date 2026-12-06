// SPDX-License-Identifier: MIT
pragma solidity ^0.8.24;

/// Local stand-in for a TapeOut processor: stores netlists and evaluates NAND-only TAP-02 netlists on chain,
/// with the same input/output bit packing (LSB-first). Used only in tests.
contract MockCircuits {
    struct C { bytes net; uint32 nIn; uint32 nOut; }
    mapping(uint256 => C) internal cs;
    uint256 public count;

    function tapeout(bytes calldata net, uint32 nIn, uint32 nOut) external returns (uint256 id) {
        id = ++count;
        cs[id] = C(net, nIn, nOut);
    }

    function setNetlist(uint256 id, bytes calldata net) external { cs[id].net = net; } // to test the hash pin

    function netlist(uint256 id) external view returns (bytes memory) { return cs[id].net; }

    function eval(uint256 id, bytes calldata inputs) external view returns (bytes memory out) {
        C storage c = cs[id];
        bytes memory net = c.net;
        uint256 nG = net.length / 7;
        uint256 nSig = 2 + c.nIn + nG;
        uint8[] memory w = new uint8[](nSig);
        w[1] = 1;
        for (uint256 i; i < c.nIn; i++) {
            uint256 byteI = i >> 3;
            w[2 + i] = byteI < inputs.length ? (uint8(inputs[byteI]) >> (i & 7)) & 1 : 0;
        }
        for (uint256 g; g < nG; g++) {
            uint256 p = g * 7;
            require(uint8(net[p]) == 0, "only NAND");
            uint256 a = (uint256(uint8(net[p + 1])) << 16) | (uint256(uint8(net[p + 2])) << 8) | uint8(net[p + 3]);
            uint256 b = (uint256(uint8(net[p + 4])) << 16) | (uint256(uint8(net[p + 5])) << 8) | uint8(net[p + 6]);
            w[2 + c.nIn + g] = 1 - (w[a] & w[b]);
        }
        out = new bytes((c.nOut + 7) / 8);
        for (uint256 j; j < c.nOut; j++) {
            if (w[nSig - c.nOut + j] == 1) out[j >> 3] = bytes1(uint8(out[j >> 3]) | uint8(1 << (j & 7)));
        }
    }
}
