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

package dayan.rvtsoc.devices

import chisel3._

import org.chipsalliance.cde.config.Parameters
import freechips.rocketchip.diplomacy.AddressSet
import freechips.rocketchip.regmapper.{RegField, RegFieldDesc, RegFieldGroup, RegWriteFn}
import freechips.rocketchip.resources.SimpleDevice
import freechips.rocketchip.tilelink.TLRegisterNode
import org.chipsalliance.diplomacy.lazymodule.{LazyModule, LazyModuleImp}

/** Control-plane command register for the cluster-wide shared resource table. */
class ResourceGlobalControlRegs(
    baseAddress: BigInt,
    size: BigInt,
    beatBytes: Int
)(implicit p: Parameters) extends LazyModule {
  require(size > 0 && (size & (size - 1)) == 0,
    s"resource control register size must be a power of two, got 0x${size.toString(16)}")
  require(baseAddress >= 0 && (baseAddress & (size - 1)) == 0,
    s"resource control register base 0x${baseAddress.toString(16)} must be aligned to size 0x${size.toString(16)}")
  require(beatBytes == 8, "resource control registers require a 64-bit control bus")

  private val device =
    new SimpleDevice("resource-global-control", Seq("cluster,resource-global-control"))

  val node = TLRegisterNode(
    address = Seq(AddressSet(baseAddress, size - 1)),
    device = device,
    beatBytes = beatBytes,
    concurrency = 1
  )

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    val io = IO(new Bundle {
      /** One uncore-clock mask for each accepted W1P initialization command. */
      val clear = Output(UInt(32.W))
    })

    // RegField's write callback is asserted only for an accepted TL write beat.
    // Keep the mask as a pulse; the table itself performs the state update on the
    // following uncore edge.
    private val clearWriteValid = WireDefault(false.B)
    private val clearWriteData = WireDefault(0.U(32.W))

    io.clear := Mux(clearWriteValid, clearWriteData, 0.U)

    node.regmap(
      0x0 -> RegFieldGroup(
        "resource_global_init",
        Some("Resource Global Manager initialization command"),
        Seq(
          RegField(
            32,
            0.U(32.W),
            RegWriteFn { (valid, data) =>
              clearWriteValid := valid
              clearWriteData := data
              true.B
            },
            RegFieldDesc(
              "resource_global_init",
              "Write a 32-bit mask to clear selected shared-resource entries. The cluster must quiesce resource users and drain accepted transactions first.",
              reset = Some(0),
              volatile = true
            )
          )
        )
      )
    )
  }
}
