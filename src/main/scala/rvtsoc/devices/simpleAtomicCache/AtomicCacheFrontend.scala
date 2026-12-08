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

package dayan.rvtsoc.devices.simpleAtomicCache

import chisel3._
import chisel3.util._

import xs.infra.axi.{ARFlit, AWFlit, AXFlit, AxiBundle, AxiComputeFunction, AxiParams, WFlit}

import dayan.rvtsoc.devices.atomicCache.{AtomicAxi5Atop => AxiAtop}

private object AxiResponse {
  val Okay: UInt = 0.U(2.W)
  val SlaveError: UInt = "b10".U(2.W)
}

private class FrontendResponseContext(
    axiParams: AxiParams
) extends Bundle {
  val id = UInt(axiParams.idBits.W)
  val address = UInt(axiParams.addrBits.W)
  val size = UInt(axiParams.sizeBits.W)
  val needsRead = Bool()
  val needsWrite = Bool()
  val waitsForBackend = Bool()
  val localError = Bool()
  val beatLast = Bool()
  val last = Bool()
}

private class FrontendRequest(
    axiParams: AxiParams,
    protocolParams: AtomicCacheProtocolParams
) extends Bundle {
  // Register address expansion/validation before operand extraction and the
  // backing-address adder. Keep metadata in the same FIFO as the operation.
  val address = UInt(protocolParams.addressBits.W)
  val size = UInt(protocolParams.sizeBits.W)
  val atop = UInt(axiParams.atopBits.W)
  val data = UInt(axiParams.dataBits.W)
  val isWrite = Bool()
  val response = new FrontendResponseContext(axiParams)
}

private class FrontendResponse(
    axiParams: AxiParams
) extends Bundle {
  val context = new FrontendResponseContext(axiParams)
  val data = UInt(64.W)
  val error = Bool()
}

class AtomicCacheFrontend(
    axiParams: AxiParams,
    protocolParams: AtomicCacheProtocolParams,
    cacheParams: AtomicCacheParams = AtomicCacheParams()
) extends Module {
  require(
    axiParams.dataBits >= 128,
    "AtomicCacheFrontend requires dataBits >= 128"
  )
  require(
    axiParams.dataBits % 64 == 0,
    "AXI dataBits must contain whole 64-bit operands"
  )
  require(
    isPow2(axiParams.dataBits / 8),
    "AXI beat bytes must be a power of two"
  )
  require(
    axiParams.atopBits >= 6,
    "AtomicCacheFrontend requires a six-bit AWATOP"
  )
  require(protocolParams.addressBits == axiParams.addrBits)
  require(protocolParams.sizeBits == axiParams.sizeBits)
  require(
    cacheParams.cacheWindowBase + cacheParams.cacheWindowBytes <=
      (BigInt(1) << axiParams.addrBits),
    "cache window must fit the frontend AXI address width"
  )

  private val beatBytes = axiParams.dataBits / 8
  private val beatOffsetBits = log2Ceil(beatBytes)
  private val byteCountWidth = log2Ceil(beatBytes + 1)
  private val inputQueueDepth = 2
  private val transactionQueueDepth = cacheParams.outstandingRequests
  private val responseQueueDepth = cacheParams.outstandingRequests

  val io = IO(new Bundle {
    val s_axi = Flipped(new AxiBundle(axiParams))
    val backend = new AtomicCacheFrontendBackendIO(protocolParams)
    val baseAddress = Input(UInt(protocolParams.addressBits.W))
    val quiesce = Input(Bool())
    val idle = Output(Bool())
  })

  private def beatByteOffset(address: UInt): UInt =
    address(beatOffsetBits - 1, 0)

  private def backendAddress(address: UInt): UInt = {
    val cacheOffset =
      address - cacheParams.cacheWindowBase.U(protocolParams.addressBits.W)
    (io.baseAddress +& cacheOffset)(protocolParams.addressBits - 1, 0)
  }

  private def byteCount(size: UInt): UInt =
    (1.U(byteCountWidth.W) << size)(byteCountWidth - 1, 0)

  private def payloadMask(size: UInt): UInt =
    VecInit(
      Seq(
        "h00000000000000ff".U(64.W),
        "h000000000000ffff".U(64.W),
        "h00000000ffffffff".U(64.W),
        "hffffffffffffffff".U(64.W)
      )
    )(size(1, 0))

  private def payloadAt(data: UInt, byteOffset: UInt, size: UInt): UInt =
    (data >> (byteOffset << 3))(63, 0) & payloadMask(size)

  private def placePayload(payload: UInt, address: UInt, size: UInt): UInt = {
    val expanded =
      Cat(0.U((axiParams.dataBits - 64).W), payload & payloadMask(size))
    (expanded << (beatByteOffset(address) << 3))(axiParams.dataBits - 1, 0)
  }

  private def naturallyAligned(address: UInt, size: UInt): Bool =
    (beatByteOffset(address) & (byteCount(size) - 1.U)) === 0.U

  private def fitsInBeat(address: UInt, size: UInt): Bool =
    beatByteOffset(address) +& byteCount(size) <= beatBytes.U

  private def exactStrobe(address: UInt, size: UInt): UInt = {
    val offset = beatByteOffset(address)
    val count = byteCount(size)
    VecInit
      .tabulate(beatBytes) { byteIndex =>
        byteIndex.U >= offset && byteIndex.U < (offset +& count)
      }
      .asUInt
  }

  private def supportsRegularBurst(ax: AXFlit): Bool =
    ax.burst === AxiComputeFunction.INCR ||
      (ax.burst === AxiComputeFunction.FIX && ax.len === 0.U) ||
      (ax.burst === AxiComputeFunction.WRAP &&
        (ax.len === 1.U || ax.len === 3.U || ax.len === 7.U || ax.len === 15.U))

  private def burstAddress(ax: AXFlit, beat: UInt): UInt = {
    val incremented = ax.addr + (beat << ax.size)
    val wrapMask = AxiComputeFunction.getMask(ax.len, ax.size).pad(axiParams.addrBits)
    Mux(
      ax.burst === AxiComputeFunction.WRAP,
      (ax.addr & ~wrapMask) | (incremented & wrapMask),
      incremented
    )
  }

  private def supportsRead(ar: ARFlit): Bool =
    supportsRegularBurst(ar) &&
      ar.size <= beatOffsetBits.U && naturallyAligned(ar.addr, ar.size) && fitsInBeat(
        ar.addr,
        ar.size
      )

  private def supportsRegularWrite(aw: AWFlit, w: WFlit): Bool =
    aw.atop === AxiAtop.NON_ATOMIC &&
      supportsRegularBurst(aw) &&
      aw.size <= beatOffsetBits.U &&
      naturallyAligned(aw.addr, aw.size) &&
      fitsInBeat(aw.addr, aw.size) &&
      Mux(aw.size > 3.U,
        (w.strb & ~exactStrobe(aw.addr, aw.size)) === 0.U,
        w.strb === exactStrobe(aw.addr, aw.size))

  private def supportsAtomicLoad(aw: AWFlit, w: WFlit): Bool =
    AxiAtop.isSupportedAtomicLoad(aw.atop) &&
      aw.size <= 3.U &&
      naturallyAligned(aw.addr, aw.size) &&
      fitsInBeat(aw.addr, aw.size) &&
      w.strb === exactStrobe(aw.addr, aw.size)

  private def supportsSwap(aw: AWFlit, w: WFlit): Bool =
    AxiAtop.isSwap(aw.atop) &&
      aw.size <= 3.U &&
      naturallyAligned(aw.addr, aw.size) &&
      fitsInBeat(aw.addr, aw.size) &&
      w.strb === exactStrobe(aw.addr, aw.size)

  private def supportsCompareAndSwap(aw: AWFlit, w: WFlit): Bool =
    AxiAtop.isCompare(aw.atop) &&
      aw.size > 0.U &&
      aw.size <= 4.U &&
      naturallyAligned(aw.addr, aw.size) &&
      fitsInBeat(aw.addr, aw.size) &&
      w.strb === exactStrobe(aw.addr, aw.size)

  private def supportsWrite(aw: AWFlit, w: WFlit): Bool =
    supportsRegularWrite(aw, w) ||
      (aw.len === 0.U && (supportsAtomicLoad(aw, w) ||
        supportsSwap(aw, w) || supportsCompareAndSwap(aw, w)))

  private def atomicNeedsReadResponse(aw: AWFlit): Bool =
    AxiAtop.isAtomicLoad(aw.atop) || AxiAtop.isSwap(aw.atop) || AxiAtop
      .isCompare(aw.atop)

  private def operationFor(aw: AWFlit): AtomicCacheOperation.Type = {
    val atomicLoadOperation = VecInit(
      Seq(
        AtomicCacheOperation.Add,
        AtomicCacheOperation.Clear,
        AtomicCacheOperation.ExclusiveOr,
        AtomicCacheOperation.Set,
        AtomicCacheOperation.SignedMax,
        AtomicCacheOperation.SignedMin,
        AtomicCacheOperation.UnsignedMax,
        AtomicCacheOperation.UnsignedMin
      )
    )(aw.atop(2, 0))
    Mux(
      AxiAtop.isAtomicLoad(aw.atop),
      atomicLoadOperation,
      Mux(
        AxiAtop.isSwap(aw.atop),
        AtomicCacheOperation.Swap,
        Mux(
          AxiAtop.isCompare(aw.atop),
          AtomicCacheOperation.CompareAndSwap,
          AtomicCacheOperation.Write
        )
      )
    )
  }

  private def readCommand(ar: ARFlit): AtomicCacheCommand = {
    val command = Wire(new AtomicCacheCommand(protocolParams))
    command.address := backendAddress(ar.addr)
    command.operation := AtomicCacheOperation.Read
    command.size := ar.size
    command.data := DontCare
    command.compareData := DontCare
    command
  }

  private def writeCommand(aw: AWFlit, w: WFlit): AtomicCacheCommand = {
    val command = Wire(new AtomicCacheCommand(protocolParams))
    val isCompare = AxiAtop.isCompare(aw.atop)
    val operationSize = Mux(isCompare, aw.size - 1.U, aw.size)
    val firstOperand = payloadAt(w.data, beatByteOffset(aw.addr), operationSize)
    val secondOperandOffset = beatByteOffset(aw.addr) + byteCount(operationSize)
    val secondOperand = payloadAt(w.data, secondOperandOffset, operationSize)

    command.address := backendAddress(aw.addr)
    command.operation := operationFor(aw)
    command.size := operationSize
    command.data := Mux(isCompare, secondOperand, firstOperand)
    command.compareData := firstOperand
    command
  }

  // AW and W are buffered independently and paired in channel order. AR has
  // its own buffer so an incomplete write never blocks an otherwise issuable
  // read request.
  private val awQueue = Module(
    new Queue(new AWFlit(axiParams), inputQueueDepth, pipe = false)
  )
  private val wQueue = Module(
    new Queue(new WFlit(axiParams), inputQueueDepth, pipe = false)
  )
  private val arQueue = Module(
    new Queue(new ARFlit(axiParams), inputQueueDepth, pipe = false)
  )

  // Count W transactions, not beats, so quiesce can finish accepted bursts
  // and pair W-before-AW traffic without admitting a new transaction.
  private val bufferedWrites = RegInit(0.U(log2Ceil(inputQueueDepth + 1).W))
  private val receivingWrite = RegInit(false.B)
  private val acceptAw = !io.quiesce || awQueue.io.count < bufferedWrites
  private val acceptW =
    !io.quiesce || receivingWrite || bufferedWrites < awQueue.io.count

  awQueue.io.enq.valid := io.s_axi.aw.valid && acceptAw
  awQueue.io.enq.bits := io.s_axi.aw.bits
  io.s_axi.aw.ready := awQueue.io.enq.ready && acceptAw
  wQueue.io.enq.valid := io.s_axi.w.valid && acceptW
  wQueue.io.enq.bits := io.s_axi.w.bits
  io.s_axi.w.ready := wQueue.io.enq.ready && acceptW
  arQueue.io.enq.valid := io.s_axi.ar.valid && !io.quiesce
  arQueue.io.enq.bits := io.s_axi.ar.bits
  io.s_axi.ar.ready := arQueue.io.enq.ready && !io.quiesce

  private val writeStarted = io.s_axi.w.fire && !receivingWrite
  private val writeFinished = wQueue.io.deq.fire && wQueue.io.deq.bits._last
  when(io.s_axi.w.fire) {
    receivingWrite := !io.s_axi.w.bits._last
  }
  when(writeStarted =/= writeFinished) {
    bufferedWrites :=
      Mux(writeStarted, bufferedWrites + 1.U, bufferedWrites - 1.U)
  }

  // A complete AW/W pair and an AR compete for the single backend command
  // port. Writes retain priority when both become ready together.
  private val requestArbiter = Module(
    new Arbiter(new FrontendRequest(axiParams, protocolParams), 2)
  )
  private val writeRequest = requestArbiter.io.in(0)
  private val readRequest = requestArbiter.io.in(1)

  // Keep each address at the queue head until its last beat is issued. The
  // backend still sees the same ordered, single-operation protocol.
  private val writeBeat = RegInit(0.U(axiParams.lenBits.W))
  private val readBeat = RegInit(0.U(axiParams.lenBits.W))
  // Byte offsets within the current AXI beat. Full writes and reads use
  // 64-bit operations; sparse wide writes use byte stores to preserve WSTRB.
  private val writePart = RegInit(0.U(beatOffsetBits.W))
  private val readPart = RegInit(0.U(beatOffsetBits.W))
  private val pairedAw = WireDefault(awQueue.io.deq.bits)
  pairedAw.addr := burstAddress(awQueue.io.deq.bits, writeBeat)
  private val pairedW = wQueue.io.deq.bits
  private val writeLast = writeBeat === pairedAw.len
  private val writeSupported = supportsWrite(pairedAw, pairedW)
  private val wideWrite = pairedAw.atop === AxiAtop.NON_ATOMIC &&
    pairedAw.size > 3.U && writeSupported
  private val sparseWrite = wideWrite && pairedW.strb =/= exactStrobe(pairedAw.addr, pairedAw.size)
  private val writeStep = Mux(sparseWrite, 1.U, 8.U)
  private val writePartLast = !wideWrite || writePart +& writeStep === byteCount(pairedAw.size)
  private val operationAw = WireDefault(pairedAw)
  when(wideWrite) {
    operationAw.addr := pairedAw.addr + writePart
    operationAw.size := Mux(sparseWrite, 0.U, 3.U)
  }
  private val maskedWrite = sparseWrite &&
    !pairedW.strb(beatByteOffset(operationAw.addr))
  private val writeOperationSize =
    Mux(AxiAtop.isCompare(pairedAw.atop), pairedAw.size - 1.U, pairedAw.size)

  // Keep read fragments contiguous so one response accumulator suffices,
  // including when an atomic write also needs an R response.
  writeRequest.valid := awQueue.io.deq.valid && wQueue.io.deq.valid && readPart === 0.U
  writeRequest.bits.address := operationAw.addr
  writeRequest.bits.size := operationAw.size
  writeRequest.bits.atop := operationAw.atop
  writeRequest.bits.data := pairedW.data
  writeRequest.bits.isWrite := true.B
  writeRequest.bits.response.id := pairedAw.id
  writeRequest.bits.response.address := pairedAw.addr
  writeRequest.bits.response.size := writeOperationSize
  writeRequest.bits.response.needsRead :=
    atomicNeedsReadResponse(pairedAw) && writeLast
  writeRequest.bits.response.needsWrite := true.B
  writeRequest.bits.response.waitsForBackend := writeSupported && !maskedWrite
  writeRequest.bits.response.localError := !writeSupported
  writeRequest.bits.response.beatLast := writePartLast
  writeRequest.bits.response.last := writeLast && writePartLast
  awQueue.io.deq.ready := writeRequest.fire && writeLast && writePartLast
  wQueue.io.deq.ready := writeRequest.fire && writePartLast

  when(writeRequest.fire) {
    assert(
      pairedW._last === writeLast,
      "AtomicCacheFrontend WLAST must match AWLEN"
    )
    writePart := Mux(writePartLast, 0.U, writePart + writeStep)
    when(writePartLast) {
      writeBeat := Mux(writeLast, 0.U, writeBeat + 1.U)
    }
  }

  private val queuedAr = WireDefault(arQueue.io.deq.bits)
  queuedAr.addr := burstAddress(arQueue.io.deq.bits, readBeat)
  private val readLast = readBeat === queuedAr.len
  private val readSupported = supportsRead(queuedAr)
  private val wideRead = queuedAr.size > 3.U && readSupported
  private val readPartLast = !wideRead || readPart +& 8.U === byteCount(queuedAr.size)
  private val operationAr = WireDefault(queuedAr)
  when(wideRead) {
    operationAr.addr := queuedAr.addr + readPart
    operationAr.size := 3.U
  }
  readRequest.valid := arQueue.io.deq.valid
  readRequest.bits.address := operationAr.addr
  readRequest.bits.size := operationAr.size
  readRequest.bits.atop := 0.U
  readRequest.bits.data := 0.U
  readRequest.bits.isWrite := false.B
  readRequest.bits.response.id := queuedAr.id
  readRequest.bits.response.address := operationAr.addr
  readRequest.bits.response.size := operationAr.size
  readRequest.bits.response.needsRead := true.B
  readRequest.bits.response.needsWrite := false.B
  readRequest.bits.response.waitsForBackend := readSupported
  readRequest.bits.response.localError := !readSupported
  readRequest.bits.response.beatLast := readPartLast
  readRequest.bits.response.last := readLast
  arQueue.io.deq.ready := readRequest.ready && readLast && readPartLast

  when(readRequest.fire) {
    readPart := Mux(readPartLast, 0.U, readPart + 8.U)
    when(readPartLast) {
      readBeat := Mux(readLast, 0.U, readBeat + 1.U)
    }
  }

  // The backend is ordered, so one FIFO entry is sufficient to associate each
  // response with its AXI metadata. Command issue and context allocation are an
  // atomic fork: neither side can advance without the other.
  private val transactionQueue = Module(
    new Queue(
      new FrontendResponseContext(axiParams),
      transactionQueueDepth,
      pipe = false
    )
  )
  private val preparedRequests = Module(
    new Queue(new FrontendRequest(axiParams, protocolParams), 2, pipe = false, flow = false)
  )
  preparedRequests.io.enq <> requestArbiter.io.out
  private val selectedRequest = preparedRequests.io.deq
  private val preparedAw = WireDefault(0.U.asTypeOf(new AWFlit(axiParams)))
  preparedAw.addr := selectedRequest.bits.address
  preparedAw.size := selectedRequest.bits.size
  preparedAw.atop := selectedRequest.bits.atop
  private val preparedW = WireDefault(0.U.asTypeOf(new WFlit(axiParams)))
  preparedW.data := selectedRequest.bits.data
  private val preparedAr = WireDefault(0.U.asTypeOf(new ARFlit(axiParams)))
  preparedAr.addr := selectedRequest.bits.address
  preparedAr.size := selectedRequest.bits.size
  private val selectedUsesBackend =
    selectedRequest.bits.response.waitsForBackend

  io.backend.command.valid :=
    selectedRequest.valid && selectedUsesBackend && transactionQueue.io.enq.ready
  io.backend.command.bits := Mux(selectedRequest.bits.isWrite,
    writeCommand(preparedAw, preparedW), readCommand(preparedAr))
  transactionQueue.io.enq.valid :=
    selectedRequest.valid && (!selectedUsesBackend || io.backend.command.ready)
  transactionQueue.io.enq.bits := selectedRequest.bits.response
  selectedRequest.ready :=
    transactionQueue.io.enq.ready && (!selectedUsesBackend || io.backend.command.ready)

  // Ordered backend data (or a locally generated validation failure) is joined
  // with the head context and committed to the response queue. This path has no
  // dependency on request admission other than finite FIFO capacity.
  private val responseQueue = Module(
    new Queue(
      new FrontendResponse(axiParams),
      responseQueueDepth,
      pipe = false,
      flow = false
    )
  )
  private val pendingResponse = transactionQueue.io.deq
  private val waitsForBackend = pendingResponse.bits.waitsForBackend
  private val responseAvailable = !waitsForBackend || io.backend.response.valid

  responseQueue.io.enq.valid := pendingResponse.valid && responseAvailable
  responseQueue.io.enq.bits.context := pendingResponse.bits
  responseQueue.io.enq.bits.data := io.backend.response.bits.data
  responseQueue.io.enq.bits.error := Mux(
    waitsForBackend,
    io.backend.response.bits.completion =/= AtomicCacheCompletion.Success,
    pendingResponse.bits.localError
  )
  pendingResponse.ready := responseQueue.io.enq.ready && responseAvailable
  io.backend.response.ready :=
    pendingResponse.valid && waitsForBackend && responseQueue.io.enq.ready

  // A response entry owns both AXI responses of an atomic transaction. The
  // single phase bit preserves the required R-before-B ordering without tying
  // response handling back into request control.
  private val responseHead = responseQueue.io.deq
  private val readResponseSent = RegInit(false.B)
  private val writeResponseError = RegInit(false.B)
  private val readResponseData = RegInit(0.U(axiParams.dataBits.W))
  private val readResponseError = RegInit(false.B)
  private val sendingRead =
    responseHead.bits.context.needsRead && !readResponseSent
  private val sendingWrite =
    responseHead.bits.context.needsWrite && responseHead.bits.context.last &&
      (!responseHead.bits.context.needsRead || readResponseSent)

  io.s_axi.r.valid := responseHead.valid && sendingRead && responseHead.bits.context.beatLast
  io.s_axi.r.bits.id := responseHead.bits.context.id
  private val assembledReadData = readResponseData | placePayload(
    responseHead.bits.data,
    responseHead.bits.context.address,
    responseHead.bits.context.size
  )
  io.s_axi.r.bits.data := assembledReadData
  io.s_axi.r.bits.resp :=
    Mux(responseHead.bits.error || readResponseError, AxiResponse.SlaveError, AxiResponse.Okay)
  io.s_axi.r.bits.last := responseHead.bits.context.last
  io.s_axi.r.bits.user := 0.U
  io.s_axi.r.bits.poison := 0.U

  io.s_axi.b.valid := responseHead.valid && sendingWrite
  io.s_axi.b.bits.id := responseHead.bits.context.id
  io.s_axi.b.bits.resp :=
    Mux(
      responseHead.bits.error || writeResponseError,
      AxiResponse.SlaveError,
      AxiResponse.Okay
    )
  io.s_axi.b.bits.user := 0.U

  responseHead.ready :=
    (sendingRead && !responseHead.bits.context.needsWrite &&
      (!responseHead.bits.context.beatLast || io.s_axi.r.ready)) ||
      (responseHead.bits.context.needsWrite && !responseHead.bits.context.last) ||
      (sendingWrite && io.s_axi.b.ready)

  when(io.s_axi.r.fire && responseHead.bits.context.needsWrite) {
    readResponseSent := true.B
  }
  when(responseHead.fire) {
    readResponseSent := false.B
    when(responseHead.bits.context.needsWrite) {
      writeResponseError := !responseHead.bits.context.last &&
        (writeResponseError || responseHead.bits.error)
    }
  }
  when(responseHead.fire && sendingRead) {
    readResponseData := Mux(responseHead.bits.context.beatLast, 0.U, assembledReadData)
    readResponseError := !responseHead.bits.context.beatLast &&
      (readResponseError || responseHead.bits.error)
  }

  when(responseHead.valid) {
    assert(
      responseHead.bits.context.needsRead || responseHead.bits.context.needsWrite,
      "response queue entry must drive at least one AXI response"
    )
  }

  io.idle :=
    !awQueue.io.deq.valid &&
      !wQueue.io.deq.valid &&
      !arQueue.io.deq.valid &&
      !preparedRequests.io.deq.valid &&
      !transactionQueue.io.deq.valid &&
      !responseQueue.io.deq.valid
}
