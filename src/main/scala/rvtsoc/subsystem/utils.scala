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

package dayan.rvtsoc.subsystem

import chisel3._

import freechips.rocketchip.amba.axi4.AXI4Bundle
import freechips.rocketchip.util.AsyncQueueParams

import xs.infra.axi.{
  AxiBundle => XsAxiBundle,
  ExtAxiBundle => LmExtAxiBundle,
  AxiParams => XsAxiParams
}
import xs.infra.axi.PortParams

object utils {
  def connectAXI4BundleAxiBundle(
      axi4Bundle: AXI4Bundle,
      axiBundle: XsAxiBundle
  ) = {
    // ar channel
    axi4Bundle.ar.bits.addr := axiBundle.ar.bits.addr
    axi4Bundle.ar.bits.id := axiBundle.ar.bits.id
    axi4Bundle.ar.bits.len := axiBundle.ar.bits.len
    axi4Bundle.ar.bits.size := axiBundle.ar.bits.size
    axi4Bundle.ar.bits.burst := axiBundle.ar.bits.burst
    axi4Bundle.ar.bits.lock := axiBundle.ar.bits.lock
    axi4Bundle.ar.bits.cache := axiBundle.ar.bits.cache
    axi4Bundle.ar.bits.prot := axiBundle.ar.bits.prot
    axi4Bundle.ar.bits.qos := axiBundle.ar.bits.qos
    axi4Bundle.ar.valid := axiBundle.ar.valid
    axiBundle.ar.ready := axi4Bundle.ar.ready

    // aw channel
    axi4Bundle.aw.bits.addr := axiBundle.aw.bits.addr
    axi4Bundle.aw.bits.id := axiBundle.aw.bits.id
    axi4Bundle.aw.bits.len := axiBundle.aw.bits.len
    axi4Bundle.aw.bits.size := axiBundle.aw.bits.size
    axi4Bundle.aw.bits.burst := axiBundle.aw.bits.burst
    axi4Bundle.aw.bits.lock := axiBundle.aw.bits.lock
    axi4Bundle.aw.bits.cache := axiBundle.aw.bits.cache
    axi4Bundle.aw.bits.prot := axiBundle.aw.bits.prot
    axi4Bundle.aw.bits.qos := axiBundle.aw.bits.qos
    axi4Bundle.aw.valid := axiBundle.aw.valid
    axiBundle.aw.ready := axi4Bundle.aw.ready

    // w channel
    axi4Bundle.w.bits.data := axiBundle.w.bits.data
    axi4Bundle.w.bits.strb := axiBundle.w.bits.strb
    axi4Bundle.w.bits.last := axiBundle.w.bits.last
    axi4Bundle.w.valid := axiBundle.w.valid
    axiBundle.w.ready := axi4Bundle.w.ready

    // b channel
    axiBundle.b.bits.id := axi4Bundle.b.bits.id
    axiBundle.b.bits.resp := axi4Bundle.b.bits.resp
    axiBundle.b.bits.user := DontCare
    axiBundle.b.valid := axi4Bundle.b.valid
    axi4Bundle.b.ready := axiBundle.b.ready

    // r channel
    axiBundle.r.bits.id := axi4Bundle.r.bits.id
    axiBundle.r.bits.data := axi4Bundle.r.bits.data
    axiBundle.r.bits.last := axi4Bundle.r.bits.last
    axiBundle.r.bits.resp := axi4Bundle.r.bits.resp
    axiBundle.r.bits.user := DontCare
    axiBundle.r.bits.poison := 0.U
    axiBundle.r.valid := axi4Bundle.r.valid
    axi4Bundle.r.ready := axiBundle.r.ready
  }

  def connectAxi(axi4Bundle: AXI4Bundle, axiBundle: XsAxiBundle) =
    connectAXI4BundleAxiBundle(axi4Bundle, axiBundle)

  def connectAxi(axi4Bundle: AXI4Bundle, extAxiBundle: LmExtAxiBundle) = {
    val axiBundle = Wire(new XsAxiBundle(extAxiBundle.params))
    axiBundle <> extAxiBundle
    connectAXI4BundleAxiBundle(axi4Bundle, axiBundle)
  }

  def connectAxiBundleAXI4Bundle(
      axiBundle: XsAxiBundle,
      axi4Bundle: AXI4Bundle
  ) = {
    // ar channel
    axiBundle.ar.bits.addr := axi4Bundle.ar.bits.addr
    axiBundle.ar.bits.id := axi4Bundle.ar.bits.id
    axiBundle.ar.bits.len := axi4Bundle.ar.bits.len
    axiBundle.ar.bits.size := axi4Bundle.ar.bits.size
    axiBundle.ar.bits.burst := axi4Bundle.ar.bits.burst
    axiBundle.ar.bits.lock := axi4Bundle.ar.bits.lock
    axiBundle.ar.bits.cache := axi4Bundle.ar.bits.cache
    axiBundle.ar.bits.prot := axi4Bundle.ar.bits.prot
    axiBundle.ar.bits.qos := axi4Bundle.ar.bits.qos
    axiBundle.ar.bits.region := DontCare
    axiBundle.ar.bits.user := DontCare
    axiBundle.ar.valid := axi4Bundle.ar.valid
    axi4Bundle.ar.ready := axiBundle.ar.ready

    // aw channel
    axiBundle.aw.bits.addr := axi4Bundle.aw.bits.addr
    axiBundle.aw.bits.id := axi4Bundle.aw.bits.id
    axiBundle.aw.bits.len := axi4Bundle.aw.bits.len
    axiBundle.aw.bits.size := axi4Bundle.aw.bits.size
    axiBundle.aw.bits.burst := axi4Bundle.aw.bits.burst
    axiBundle.aw.bits.lock := axi4Bundle.aw.bits.lock
    axiBundle.aw.bits.cache := axi4Bundle.aw.bits.cache
    axiBundle.aw.bits.prot := axi4Bundle.aw.bits.prot
    axiBundle.aw.bits.qos := axi4Bundle.aw.bits.qos
    axiBundle.aw.bits.region := DontCare
    axiBundle.aw.bits.user := DontCare
    axiBundle.aw.bits.atop := 0.U
    axiBundle.aw.valid := axi4Bundle.aw.valid
    axi4Bundle.aw.ready := axiBundle.aw.ready

    // w channel
    axiBundle.w.bits.data := axi4Bundle.w.bits.data
    axiBundle.w.bits.strb := axi4Bundle.w.bits.strb
    axiBundle.w.bits.last := axi4Bundle.w.bits.last
    axiBundle.w.bits.user := DontCare
    axiBundle.w.bits.poison := 0.U
    axiBundle.w.valid := axi4Bundle.w.valid
    axi4Bundle.w.ready := axiBundle.w.ready

    // b channel
    axi4Bundle.b.bits.id := axiBundle.b.bits.id
    axi4Bundle.b.bits.resp := axiBundle.b.bits.resp
    axi4Bundle.b.valid := axiBundle.b.valid
    axiBundle.b.ready := axi4Bundle.b.ready

    // r channel
    axi4Bundle.r.bits.id := axiBundle.r.bits.id
    axi4Bundle.r.bits.data := axiBundle.r.bits.data
    axi4Bundle.r.bits.last := axiBundle.r.bits.last
    axi4Bundle.r.bits.resp := axiBundle.r.bits.resp
    axi4Bundle.r.valid := axiBundle.r.valid
    axiBundle.r.ready := axi4Bundle.r.ready
  }

  def connectAxi(
      axiBundle: XsAxiBundle,
      axi4Bundle: AXI4Bundle
  ) = connectAxiBundleAXI4Bundle(axiBundle, axi4Bundle)

  def connectAxi(extAxiBundle: LmExtAxiBundle, axi4Bundle: AXI4Bundle) = {
    val axiBundle = Wire(new XsAxiBundle(extAxiBundle.params))
    connectAxiBundleAXI4Bundle(axiBundle, axi4Bundle)
    extAxiBundle <> axiBundle
    extAxiBundle.awatop := 0.U
  }

  def genXbarSlvp(names: Seq[String], axip: XsAxiParams): Seq[PortParams] =
    names.map { name =>
      PortParams(
        axip = axip,
        async = Some(AsyncQueueParams()),
        name = name
      )
    }
}
