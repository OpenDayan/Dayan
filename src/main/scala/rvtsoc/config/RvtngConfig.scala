/*
 * Copyright (c) 2026 Institute of Computing Technology, Chinese Academy of Sciences
 * SPDX-License-Identifier: MulanPSL-2.0
 *
 * Dayan is licensed under the Mulan PSL v2.
 * You can use this software according to the terms and conditions of the Mulan PSL v2.
 * You may obtain a copy of Mulan PSL v2 at:
 *
 *     http://license.coscl.org.cn/MulanPSL2
 *
 * THIS SOFTWARE IS PROVIDED ON AN "AS IS" BASIS, WITHOUT WARRANTIES OF ANY KIND,
 * EITHER EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO NON-INFRINGEMENT,
 * MERCHANTABILITY OR FIT FOR A PARTICULAR PURPOSE.
 * See the Mulan PSL v2 for more details.
 */

package dayan.rvtsoc.config

import chisel3._
import chisel3.util._

import org.chipsalliance.cde.config._

import rvtng.flexvec.VecParams
import rvtng.neovec.{VecParams => NeoVecParams}
import rvtng.neomat.MatParams
import rvtng.neodma.NeoDMAParams
import rvtng.neouram.URAMParms
import rvtng.top.RVTNGTopConfig
import rvtng.bus.AXI4URAMUser

import freechips.rocketchip.amba.axi4._

import dayan.rvtsoc.subsystem.XbarParamsKey

case class RvtngParams(
    matParams: MatParams = MatParams(cM = 4, cN = 8, cK = 32), // 2T FP8 @ 1 GHz
    dmaParams: NeoDMAParams = NeoDMAParams(),
    vecParams: VecParams = VecParams(),
    vecBytes: Int = 32,
    uramParams: URAMParms = URAMParms(),
    axiAddrBits: Int = 40,
    uramIdBits: Int = 9,
    config: RVTNGTopConfig = RVTNGTopConfig()
) {
  val uramAddrBits: Int = uramParams.addrWidth

  require(
    uramAddrBits < axiAddrBits,
    s"local URAM address width $uramAddrBits must be smaller than the $axiAddrBits-bit AXI address"
  )

  val axi4sParms = AXI4URAMUser.bundleParameters(
    addrBits = axiAddrBits,
    dataBits = dmaParams.dataBits,
    idBits = uramIdBits
  )
  val macroParams = NeoVecParams(uramParms = uramParams, vecBytes = vecBytes)
}

case object RvtngParamsKey extends Field[Option[RvtngParams]](None)

class RvtngConfig
    extends Config((site, here, up) => { case RvtngParamsKey =>
      val xbar = up(XbarParamsKey)
      val uramParams = URAMParms(uramBank = 16)
      Some(
        RvtngParams(
          matParams = MatParams(cM = 4, cN = 8, cK = 32, uramParms = uramParams),
          dmaParams = NeoDMAParams(addressBits = xbar.tensorAxip.addrBits,
            log2MaxOutStanding = xbar.tensorIdBits, uramParams = uramParams),
          vecParams = VecParams(maxVecGroup = 1, uramParms = uramParams),
          vecBytes = 32,
          axiAddrBits = xbar.uramAxip.addrBits,
          uramIdBits = xbar.uramAxip.idBits,
          uramParams = uramParams
        )
      )
    })
