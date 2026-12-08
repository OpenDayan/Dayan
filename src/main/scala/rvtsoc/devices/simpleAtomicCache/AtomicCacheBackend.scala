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

import xs.infra.axi.{AxiBundle, AxiParams}
import xs.utils.mbist.MbistPipeline
import xs.utils.sram.SRAMTemplate

private object RefillState extends ChiselEnum {
  val idle, drain, tagRead, tagCheck, victimReadIssue, victimReadCapture,
      writeback, writebackResponse,
      refillAddress, refillData, install, invalidate, flushComplete = Value
}

private class TagEntry(tagBits: Int) extends Bundle {
  val tag = UInt(tagBits.W)
  val valid = Bool()
  val dirty = Bool()
}

private class Stage1Entry(
    protocolParams: AtomicCacheProtocolParams,
    wayBits: Int
) extends Bundle {
  val command = new AtomicCacheCommand(protocolParams)
  val sramRead = Bool()
  val forwarded = Bool()
  val forwardedWord = UInt(64.W)
  val forwardedWay = UInt(wayBits.W)
}

private class Stage2Entry(
    protocolParams: AtomicCacheProtocolParams,
    ways: Int,
    wayBits: Int,
    tagBits: Int
) extends Bundle {
  val command = new AtomicCacheCommand(protocolParams)
  val hit = Bool()
  val hitWay = UInt(wayBits.W)
  val forwarded = Bool()
  val forwardedWord = UInt(64.W)
  val wayValid = UInt(ways.W)
  val wayDirty = UInt(ways.W)
  val wayTags = Vec(ways, UInt(tagBits.W))
  val wayData = Vec(ways, UInt(64.W))
}

private class RefillEntry(
    protocolParams: AtomicCacheProtocolParams,
    setBits: Int,
    wayBits: Int,
    tagBits: Int
) extends Bundle {
  val lineAddress = UInt(protocolParams.addressBits.W)
  val set = UInt(setBits.W)
  val tag = UInt(tagBits.W)
  val way = UInt(wayBits.W)
  val flush = Bool()
}

/** Three-stage, non-stalling main pipeline with blocking refill ownership.
  *
  * Stage 0 reads all tag/data ways unless Stage 2 owns a data write. A same-word
  * Stage-2 write is forwarded instead of read. Stage 1 performs tag comparison
  * and a second RAW check. Stage 2 selects/forwards the old value, executes the
  * ALU, writes the selected data way and either responds or enters replay/refill.
  */
class AtomicCacheBackend(
    protocolParams: AtomicCacheProtocolParams,
    cacheParams: AtomicCacheParams,
    memoryAxiParams: AxiParams
) extends Module {
  private val ways = cacheParams.ways
  private val wayBits = log2Ceil(ways)
  private val bankCount = ways
  private val bankBits = log2Ceil(bankCount)
  private val setBits = cacheParams.setIndexBits
  private val wordBits = cacheParams.lineOffsetBits - 3
  private val wordsPerBank = cacheParams.lineWords / bankCount
  private val wordGroupBits = wordBits - bankBits
  private val lineGroupCounterBits = math.max(1, wordGroupBits)
  private val tagBits =
    protocolParams.addressBits - cacheParams.lineOffsetBits - setBits
  private val dataDepth = cacheParams.setCount * ways * wordsPerBank

  private val responseDepth = cacheParams.outstandingRequests
  private val responseCountBits = log2Ceil(responseDepth + 1)
  private val replayDepth = 2
  private val refillDepth = 2

  private val memoryBeatBytes = memoryAxiParams.dataBits / 8
  private val memoryBeatWords = memoryAxiParams.dataBits / 64
  private val memoryBeatSize = log2Ceil(memoryBeatBytes)
  private val lineBeatCount = cacheParams.lineBytes / memoryBeatBytes
  private val lineBeatBits = math.max(1, log2Ceil(lineBeatCount))
  private val lineWordCounterBits = log2Ceil(cacheParams.lineWords)

  require(ways >= 2 && isPow2(ways), "AtomicCacheBackend requires power-of-two ways/BANKS")
  require(cacheParams.lineWords % bankCount == 0)
  require(memoryAxiParams.dataBits % 64 == 0)
  require(isPow2(memoryBeatBytes))
  require(cacheParams.lineBytes % memoryBeatBytes == 0)
  require(lineBeatCount > 0 && lineBeatCount <= (1 << memoryAxiParams.lenBits))
  require(memoryAxiParams.addrBits >= protocolParams.addressBits)
  require(tagBits > 0)

  val io = IO(new Bundle {
    val frontend = Flipped(new AtomicCacheFrontendBackendIO(protocolParams))
    val m_axi = new AxiBundle(memoryAxiParams)
    val idle = Output(Bool())
  })

  import RefillState._

  // One 1RW tag SRAM contains all ways. Bit writes let a hit update only the
  // selected way's dirty bit while its data SRAM writes the new 64-bit word.
  private val tagArray = Module(new SRAMTemplate(
    gen = new TagEntry(tagBits),
    set = cacheParams.setCount,
    way = ways,
    singlePort = true,
    shouldReset = true,
    useBitmask = true,
    hasMbist = true
  ))
  private val dataBanks = Seq.fill(bankCount)(Module(new SRAMTemplate(
    gen = UInt(64.W),
    set = dataDepth,
    way = 1,
    singlePort = true,
    hasMbist = true
  )))
  MbistPipeline.PlaceMbistPipeline(1, "AtomicCacheMbist", true)

  private val nextVictim = RegInit(
    VecInit(Seq.fill(cacheParams.setCount)(0.U(wayBits.W)))
  )

  private val tagReadData = tagArray.io.r.resp.data
  private val memReadData = VecInit(dataBanks.map(_.io.r.resp.data(0)))

  when(tagArray.io.r.req.valid) {
    assert(tagArray.io.r.req.ready, "tag SRAM read must be ready after initialization")
  }
  when(tagArray.io.w.req.valid) {
    assert(tagArray.io.w.req.ready, "tag SRAM write must be ready after initialization")
  }
  dataBanks.foreach { array =>
    when(array.io.r.req.valid) {
      assert(array.io.r.req.ready, "data SRAM read must be ready after initialization")
    }
    when(array.io.w.req.valid) {
      assert(array.io.w.req.ready, "data SRAM write must be ready after initialization")
    }
  }

  // Response reservations cover queued responses plus commands in the main
  // pipeline/replay/refill machinery.
  private val responseQueue = Module(
    new Queue(new AtomicCacheResponse, responseDepth, flow = true)
  )
  private val responseCredits = RegInit(responseDepth.U(responseCountBits.W))

  io.frontend.response <> responseQueue.io.deq
  private val responsePop = io.frontend.response.fire

  // Replay is a two-entry FIFO. Entries already own a response credit.
  private val replayQueue = Module(
    new Queue(new AtomicCacheCommand(protocolParams), replayDepth)
  )
  private val replayValid = replayQueue.io.deq.valid
  private val replayHead = replayQueue.io.deq.bits

  // Refill is an unordered two-entry CAM. A way is reserved when an entry is
  // allocated so two misses to one set select different ways.
  private val refillValid = RegInit(VecInit(Seq.fill(refillDepth)(false.B)))
  private val refillEntries = Reg(
    Vec(
      refillDepth,
      new RefillEntry(protocolParams, setBits, wayBits, tagBits)
    )
  )
  private val refillAny = refillValid.asUInt.orR

  private val refillState = RegInit(idle)
  private val activeLineAddress = Reg(UInt(protocolParams.addressBits.W))
  private val activeSet = Reg(UInt(setBits.W))
  private val activeTag = Reg(UInt(tagBits.W))
  private val activeWay = Reg(UInt(wayBits.W))
  private val activeFlush = Reg(Bool())
  private val victimTag = Reg(UInt(tagBits.W))
  private val lineBuffer = Reg(Vec(cacheParams.lineWords, UInt(64.W)))
  private val lineGroupIndex = Reg(UInt(lineGroupCounterBits.W))
  private val memoryBeatIndex = Reg(UInt(lineBeatBits.W))
  private val writebackLastBeat = memoryBeatIndex === (lineBeatCount - 1).U
  private val writebackAddressDone = RegInit(false.B)
  private val writebackDataDone = RegInit(false.B)
  private val refillDataRow = if (wordGroupBits == 0) {
    Cat(activeSet, activeWay)
  } else {
    Cat(activeSet, activeWay, lineGroupIndex)
  }
  private val refillBufferIndexByBank = VecInit.tabulate(bankCount) { bank =>
    val wordInGroup = bank.U(bankBits.W) ^ activeWay
    if (wordGroupBits == 0) wordInGroup
    else Cat(lineGroupIndex, wordInGroup)
  }

  // Main pipeline registers.
  private val s1Valid = RegInit(false.B)
  private val s1 = Reg(new Stage1Entry(protocolParams, wayBits))
  private val s2Valid = RegInit(false.B)
  private val s2 = Reg(new Stage2Entry(protocolParams, ways, wayBits, tagBits))

  // --------------------------------------------------------------------------
  // Stage 2: old-data select, atomic ALU, SRAM write and recovery decisions.
  // --------------------------------------------------------------------------
  private val s2Set = s2.command.address(
    cacheParams.lineOffsetBits + setBits - 1,
    cacheParams.lineOffsetBits
  )
  private val s2Tag = s2.command.address(
    protocolParams.addressBits - 1,
    cacheParams.lineOffsetBits + setBits
  )
  private val s2Word = s2.command.address(cacheParams.lineOffsetBits - 1, 3)
  private val s2DataBank = s2Word(bankBits - 1, 0) ^ s2.hitWay
  private val s2DataRow = if (wordGroupBits == 0) {
    Cat(s2Set, s2.hitWay)
  } else {
    Cat(s2Set, s2.hitWay, s2Word(wordBits - 1, bankBits))
  }
  private val s2LineAddress = Cat(
    s2.command.address(protocolParams.addressBits - 1, cacheParams.lineOffsetBits),
    0.U(cacheParams.lineOffsetBits.W)
  )

  private val s2HitData = Mux1H(UIntToOH(s2.hitWay, ways), s2.wayData)
  private val s2OldWord = Mux(s2.forwarded, s2.forwardedWord, s2HitData)
  private val s2PayloadMask = VecInit(Seq(
    "h00000000000000ff".U(64.W),
    "h000000000000ffff".U(64.W),
    "h00000000ffffffff".U(64.W),
    "hffffffffffffffff".U(64.W)
  ))(s2.command.size(1, 0))
  private val s2ByteShift = s2.command.address(2, 0) << 3
  private val s2OldData =
    (s2OldWord >> s2ByteShift)(63, 0) & s2PayloadMask
  private val s2Operand = s2.command.data & s2PayloadMask
  private val s2CompareData = s2.command.compareData & s2PayloadMask

  private val s2SignedOld = VecInit(Seq(
    Cat(Fill(56, s2OldData(7)), s2OldData(7, 0)),
    Cat(Fill(48, s2OldData(15)), s2OldData(15, 0)),
    Cat(Fill(32, s2OldData(31)), s2OldData(31, 0)),
    s2OldData
  ))(s2.command.size(1, 0)).asSInt
  private val s2SignedOperand = VecInit(Seq(
    Cat(Fill(56, s2Operand(7)), s2Operand(7, 0)),
    Cat(Fill(48, s2Operand(15)), s2Operand(15, 0)),
    Cat(Fill(32, s2Operand(31)), s2Operand(31, 0)),
    s2Operand
  ))(s2.command.size(1, 0)).asSInt

  private val s2AluData = Mux1H(Seq(
    s2.command.operation.isOneOf(
      AtomicCacheOperation.Write,
      AtomicCacheOperation.Swap,
      AtomicCacheOperation.CompareAndSwap
    ) -> s2Operand,
    (s2.command.operation === AtomicCacheOperation.Add) -> (s2OldData + s2Operand),
    (s2.command.operation === AtomicCacheOperation.Clear) -> (s2OldData & ~s2Operand),
    (s2.command.operation === AtomicCacheOperation.ExclusiveOr) -> (s2OldData ^ s2Operand),
    (s2.command.operation === AtomicCacheOperation.Set) -> (s2OldData | s2Operand),
    (s2.command.operation === AtomicCacheOperation.SignedMax) ->
      Mux(s2SignedOld >= s2SignedOperand, s2OldData, s2Operand),
    (s2.command.operation === AtomicCacheOperation.SignedMin) ->
      Mux(s2SignedOld <= s2SignedOperand, s2OldData, s2Operand),
    (s2.command.operation === AtomicCacheOperation.UnsignedMax) ->
      Mux(s2OldData >= s2Operand, s2OldData, s2Operand),
    (s2.command.operation === AtomicCacheOperation.UnsignedMin) ->
      Mux(s2OldData <= s2Operand, s2OldData, s2Operand)
  ))

  private val s2AluResult = s2AluData & s2PayloadMask
  private val s2ShiftedMask = (s2PayloadMask << s2ByteShift)(63, 0)
  private val s2ShiftedData = (s2AluResult << s2ByteShift)(63, 0)
  private val s2NewWord = (s2OldWord & ~s2ShiftedMask) | s2ShiftedData
  private val s2IsFlush = s2.command.operation === AtomicCacheOperation.Flush
  private val s2IsCompare =
    s2.command.operation === AtomicCacheOperation.CompareAndSwap
  private val s2Mutates = !s2.command.operation.isOneOf(
    AtomicCacheOperation.Read,
    AtomicCacheOperation.Flush
  )
  private val s2CompareMatches = s2OldData === s2CompareData

  private val refillBusy = refillState =/= idle
  private val recoveryPending = refillBusy || replayValid
  private val s2ValidDirtyMask = s2.wayValid & s2.wayDirty
  private val s2HasDirtyLine = s2ValidDirtyMask.orR
  private val s2FlushWay = OHToUInt(PriorityEncoderOH(s2ValidDirtyMask))
  private val s2FlushInvalidateMask = ~s2ValidDirtyMask
  // A normal command completes on a hit. A set-wide Flush writes back one
  // dirty way at a time and is replayed until no dirty line remains.
  private val s2OperationComplete = Mux(s2IsFlush, !s2HasDirtyLine, s2.hit)
  private val s2Responds = s2Valid && s2OperationComplete && !recoveryPending
  private val s2MustReplay = s2Valid && !s2Responds
  private val s2NeedsRefill =
    s2Valid && ((!s2IsFlush && !s2.hit) ||
      (s2IsFlush && s2HasDirtyLine && !recoveryPending))
  private val s2WritesMem =
    s2Responds && s2Mutates && (!s2IsCompare || s2CompareMatches)
  private val s2ClearsFlushTags =
    s2Valid && s2IsFlush && !recoveryPending && s2FlushInvalidateMask.orR

  // --------------------------------------------------------------------------
  // Refill CAM allocation and same-set way reservation.
  // --------------------------------------------------------------------------
  private val refillLineMatch = VecInit.tabulate(refillDepth) { index =>
    refillValid(index) &&
    refillEntries(index).lineAddress === s2LineAddress &&
    !refillEntries(index).flush
  }.asUInt
  private val refillAlreadyTracked = refillLineMatch.orR
  private val refillFreeMask = VecInit(refillValid.map(!_)).asUInt
  private val refillHasFree = refillFreeMask.orR
  private val refillFreeIndex = PriorityEncoder(refillFreeMask)

  private val reservedWayMask = VecInit.tabulate(ways) { way =>
    VecInit.tabulate(refillDepth) { index =>
      refillValid(index) &&
      !refillEntries(index).flush &&
      refillEntries(index).set === s2Set &&
      refillEntries(index).way === way.U
    }.asUInt.orR
  }.asUInt
  private val availableWayMask = ~reservedWayMask
  private val invalidAvailableMask = (~s2.wayValid) & availableWayMask
  private val preferredWayMask = UIntToOH(nextVictim(s2Set), ways) & availableWayMask
  private val refillVictimMask = Mux(
    invalidAvailableMask.orR,
    PriorityEncoderOH(invalidAvailableMask),
    Mux(
      preferredWayMask.orR,
      preferredWayMask,
      PriorityEncoderOH(availableWayMask)
    )
  )
  private val refillVictimWay = OHToUInt(refillVictimMask)
  private val refillPush =
    s2NeedsRefill && (s2IsFlush || !refillAlreadyTracked)
  private val s2FlushLineAddress = Cat(
    s2.wayTags(s2FlushWay),
    s2Set,
    0.U(cacheParams.lineOffsetBits.W)
  )

  when(refillPush) {
    assert(refillHasFree, "two-entry refill CAM overflow")
    when(!s2IsFlush) {
      assert(availableWayMask.orR, "same-set refill has no unreserved way")
    }
    refillValid(refillFreeIndex) := true.B
    refillEntries(refillFreeIndex).lineAddress :=
      Mux(s2IsFlush, s2FlushLineAddress, s2LineAddress)
    refillEntries(refillFreeIndex).set := s2Set
    refillEntries(refillFreeIndex).tag :=
      Mux(s2IsFlush, s2.wayTags(s2FlushWay), s2Tag)
    refillEntries(refillFreeIndex).way :=
      Mux(s2IsFlush, s2FlushWay, refillVictimWay)
    refillEntries(refillFreeIndex).flush := s2IsFlush
    when(refillState === idle) {
      refillState := drain
    }
  }

  // --------------------------------------------------------------------------
  // Stage 0 selection: refill blocks all requests; replay has priority.
  // --------------------------------------------------------------------------
  private val replaySelected = replayValid
  private val s0Command =
    Mux(replaySelected, replayHead, io.frontend.command.bits)

  private val s0SameWordAsS2 =
    s0Command.address(protocolParams.addressBits - 1, 3) ===
      s2.command.address(protocolParams.addressBits - 1, 3)
  private val s0UsesForwarding =
    s2WritesMem && s0SameWordAsS2 &&
      s0Command.operation =/= AtomicCacheOperation.Flush
  private val s0PortAvailable =
    (!s2WritesMem || s0UsesForwarding) && !s2ClearsFlushTags
  private val s2AllowsYounger = !s2Valid || s2Responds
  private val s0CanLaunch =
    !refillBusy && s2AllowsYounger && s0PortAvailable

  io.frontend.command.ready :=
    !replaySelected &&
      responseCredits =/= 0.U &&
      s0CanLaunch

  private val externalLaunch = io.frontend.command.fire
  private val replayLaunch = replayQueue.io.deq.fire
  private val s0Launch = externalLaunch || replayLaunch
  private val s0Set = s0Command.address(
    cacheParams.lineOffsetBits + setBits - 1,
    cacheParams.lineOffsetBits
  )
  private val s0Word = s0Command.address(cacheParams.lineOffsetBits - 1, 3)
  private val s0WayByBank = VecInit.tabulate(bankCount) { bank =>
    s0Word(bankBits - 1, 0) ^ bank.U(bankBits.W)
  }
  private val s0DataRowByBank = VecInit.tabulate(bankCount) { bank =>
    if (wordGroupBits == 0) {
      Cat(s0Set, s0WayByBank(bank))
    } else {
      Cat(s0Set, s0WayByBank(bank), s0Word(wordBits - 1, bankBits))
    }
  }
  private val s0Forwarded = s0Launch && s0UsesForwarding

  when(externalLaunch) {
    assert(s0Command.size <= 3.U, "backend command size must be <= 8 bytes")
    assert(
      (s0Command.address(2, 0) & ((1.U(4.W) << s0Command.size) - 1.U)) === 0.U,
      "backend command must be naturally aligned"
    )
  }

  // --------------------------------------------------------------------------
  // Stage 1: SRAM tag compare plus a second RAW check against current Stage 2.
  // --------------------------------------------------------------------------
  private val s1Tag = s1.command.address(
    protocolParams.addressBits - 1,
    cacheParams.lineOffsetBits + setBits
  )
  private val s1Word = s1.command.address(cacheParams.lineOffsetBits - 1, 3)
  private val s1DataByWay = VecInit.tabulate(ways) { way =>
    memReadData(s1Word(bankBits - 1, 0) ^ way.U(bankBits.W))
  }
  private val s1ReadHitMask = VecInit.tabulate(ways) { way =>
    s1.sramRead && tagReadData(way).valid && tagReadData(way).tag === s1Tag
  }.asUInt
  private val s1ReadHit = s1ReadHitMask.orR
  private val s1ReadHitWay = OHToUInt(PriorityEncoderOH(s1ReadHitMask))
  private val s1RawFromS2 =
    s1Valid &&
      s2WritesMem &&
      s1.command.address(protocolParams.addressBits - 1, 3) ===
        s2.command.address(protocolParams.addressBits - 1, 3)
  private val s1Forwarded = s1.forwarded || s1RawFromS2
  private val s1Hit = s1ReadHit || s1Forwarded
  private val s1HitWay = Mux(
    s1RawFromS2,
    s2.hitWay,
    Mux(s1.forwarded, s1.forwardedWay, s1ReadHitWay)
  )
  private val s1ForwardedWord = Mux(
    s1RawFromS2,
    s2NewWord,
    s1.forwardedWord
  )

  when(s1Valid && s1.sramRead) {
    assert(tagArray.io.r.resp.valid, "tag SRAM response must return in one cycle")
    dataBanks.foreach { array =>
      assert(array.io.r.resp.valid, "data SRAM response must return in one cycle")
    }
  }

  // The pipeline always advances; refill starts only after these valids drain.
  s2Valid := s1Valid
  when(s1Valid) {
    s2.command := s1.command
    s2.hit := s1Hit
    s2.hitWay := s1HitWay
    s2.forwarded := s1Forwarded
    s2.forwardedWord := s1ForwardedWord
    s2.wayValid := VecInit(tagReadData.map(_.valid)).asUInt
    s2.wayDirty := VecInit(tagReadData.map(_.dirty)).asUInt
    s2.wayTags := VecInit(tagReadData.map(_.tag))
    s2.wayData := s1DataByWay
  }

  s1Valid := s0Launch
  when(s0Launch) {
    s1.command := s0Command
    s1.sramRead := !s0Forwarded
    s1.forwarded := s0Forwarded
    s1.forwardedWord := s2NewWord
    s1.forwardedWay := s2.hitWay
  }

  // --------------------------------------------------------------------------
  // Replay FIFO. A miss and every request behind recovery is replayed in order.
  // --------------------------------------------------------------------------
  replayQueue.io.enq.valid := s2MustReplay
  replayQueue.io.enq.bits := s2.command
  replayQueue.io.deq.ready := s0CanLaunch

  when(replayQueue.io.enq.valid) {
    assert(replayQueue.io.enq.ready, "two-entry replay queue overflow")
  }

  // --------------------------------------------------------------------------
  // Refill FSM. It owns all SRAM ports while active. Every data bank transfers
  // one 8-byte word per SRAM cycle while the line buffer bridges memory AXI.
  // --------------------------------------------------------------------------
  private val refillSelectMask = PriorityEncoderOH(refillValid.asUInt)
  private val refillSelectIndex = OHToUInt(refillSelectMask)
  private val pipelineEmpty = !s1Valid && !s2Valid

  when(refillState === drain && pipelineEmpty) {
    assert(refillAny, "draining refill state must own a pending CAM entry")
    activeLineAddress := refillEntries(refillSelectIndex).lineAddress
    activeSet := refillEntries(refillSelectIndex).set
    activeTag := refillEntries(refillSelectIndex).tag
    activeWay := refillEntries(refillSelectIndex).way
    activeFlush := refillEntries(refillSelectIndex).flush
    refillValid(refillSelectIndex) := false.B
    refillState := tagRead
  }

  assert(!(refillAny && refillState === idle), "pending refill must leave idle")

  private val refillTargetValid = tagReadData(activeWay).valid
  private val refillTargetDirty = tagReadData(activeWay).dirty

  when(refillState === tagRead && tagArray.io.r.req.fire) {
    refillState := tagCheck
  }

  when(refillState === tagCheck) {
    assert(tagArray.io.r.resp.valid, "refill tag response must return in one cycle")
    victimTag := tagReadData(activeWay).tag
    when(refillTargetValid && refillTargetDirty) {
      lineGroupIndex := 0.U
      refillState := victimReadIssue
    }.elsewhen(activeFlush) {
      refillState := Mux(refillTargetValid, invalidate, flushComplete)
    }.otherwise {
      refillState := refillAddress
    }
  }

  private val activeDataReadFire =
    VecInit(dataBanks.map(_.io.r.req.fire)).asUInt.andR
  private val activeDataResponseValid =
    VecInit(dataBanks.map(_.io.r.resp.valid)).asUInt.andR

  when(refillState === victimReadIssue && activeDataReadFire) {
    refillState := victimReadCapture
  }

  when(refillState === victimReadCapture) {
    assert(activeDataResponseValid, "all victim SRAM banks must respond together")
    for (bank <- 0 until bankCount) {
      lineBuffer(refillBufferIndexByBank(bank)) := memReadData(bank)
    }
    when(lineGroupIndex === (wordsPerBank - 1).U) {
      memoryBeatIndex := 0.U
      writebackAddressDone := false.B
      writebackDataDone := false.B
      refillState := writeback
    }.otherwise {
      lineGroupIndex := lineGroupIndex + 1.U
      refillState := victimReadIssue
    }
  }

  when(refillState === writeback) {
    val lastWriteBeatFired = io.m_axi.w.fire && writebackLastBeat
    when(io.m_axi.aw.fire) {
      writebackAddressDone := true.B
    }
    when(io.m_axi.w.fire) {
      when(writebackLastBeat) {
        writebackDataDone := true.B
      }.otherwise {
        memoryBeatIndex := memoryBeatIndex + 1.U
      }
    }
    when(
      (writebackAddressDone || io.m_axi.aw.fire) &&
      (writebackDataDone || lastWriteBeatFired)
    ) {
      refillState := writebackResponse
    }
  }

  when(io.m_axi.b.fire) {
    assert(io.m_axi.b.bits.resp === 0.U, "cache writeback must complete with OKAY")
    refillState := Mux(activeFlush, invalidate, refillAddress)
  }

  when(io.m_axi.ar.fire) {
    memoryBeatIndex := 0.U
    refillState := refillData
  }

  when(io.m_axi.r.fire) {
    assert(io.m_axi.r.bits.resp === 0.U, "cache refill must complete with OKAY")
    for (lane <- 0 until memoryBeatWords) {
      val bufferIndex =
        ((memoryBeatIndex * memoryBeatWords.U) + lane.U)(lineWordCounterBits - 1, 0)
      lineBuffer(bufferIndex) :=
        io.m_axi.r.bits.data((lane + 1) * 64 - 1, lane * 64)
    }

    val expectedLast = memoryBeatIndex === (lineBeatCount - 1).U
    when(io.m_axi.r.bits._last || expectedLast) {
      assert(io.m_axi.r.bits._last === expectedLast, "cache refill RLAST mismatch")
      lineGroupIndex := 0.U
      refillState := install
    }.otherwise {
      memoryBeatIndex := memoryBeatIndex + 1.U
    }
  }

  private val activeDataWriteFire =
    VecInit(dataBanks.map(_.io.w.req.fire)).asUInt.andR

  when(refillState === install && activeDataWriteFire) {
    when(lineGroupIndex === (wordsPerBank - 1).U) {
      assert(tagArray.io.w.req.fire, "last refill word and tag must commit together")
      nextVictim(activeSet) := Mux(
        activeWay === (ways - 1).U,
        0.U,
        activeWay + 1.U
      )
      refillState := Mux(refillAny, drain, idle)
    }.otherwise {
      lineGroupIndex := lineGroupIndex + 1.U
    }
  }

  when(refillState === invalidate && tagArray.io.w.req.fire) {
    refillState := flushComplete
  }

  // --------------------------------------------------------------------------
  // SRAM port ownership: refill > Stage-2 write > Stage-0 parallel read.
  // --------------------------------------------------------------------------
  private val dirtyFieldMask = Wire(new TagEntry(tagBits))
  dirtyFieldMask.tag := 0.U
  dirtyFieldMask.valid := false.B
  dirtyFieldMask.dirty := true.B
  private val validDirtyFieldMask = Wire(new TagEntry(tagBits))
  validDirtyFieldMask.tag := 0.U
  validDirtyFieldMask.valid := true.B
  validDirtyFieldMask.dirty := true.B
  private val fullTagFieldMask = Fill(tagBits + 2, true.B)
  private val installLastGroup = lineGroupIndex === (wordsPerBank - 1).U

  private val refillTagRead = refillState === tagRead
  private val s0SramRead = s0Launch && !s0Forwarded
  private val installTagWrite = refillState === install && installLastGroup
  private val invalidateTagWrite = refillState === invalidate
  private val dirtyTagWrite = s2WritesMem
  private val flushTagWrite = s2ClearsFlushTags
  private val tagWriteValid =
    installTagWrite || invalidateTagWrite || dirtyTagWrite || flushTagWrite
  private val tagWriteWay = Mux(dirtyTagWrite, s2.hitWay, activeWay)

  tagArray.io.r.req.valid := refillTagRead || s0SramRead
  tagArray.io.r.req.bits.setIdx := Mux(refillTagRead, activeSet, s0Set)
  tagArray.io.w.req.valid := tagWriteValid
  tagArray.io.w.req.bits.setIdx :=
    Mux(dirtyTagWrite || flushTagWrite, s2Set, activeSet)
  tagArray.io.w.req.bits.data.foreach { entry =>
    entry.tag := activeTag
    entry.valid := installTagWrite
    entry.dirty := dirtyTagWrite
  }
  tagArray.io.w.req.bits.waymask.get := Mux(
    flushTagWrite,
    s2FlushInvalidateMask,
    UIntToOH(tagWriteWay, ways)
  )
  tagArray.io.w.req.bits.bitmask.get := Mux(
    dirtyTagWrite,
    dirtyFieldMask.asUInt,
    Mux(flushTagWrite, validDirtyFieldMask.asUInt, fullTagFieldMask)
  )
  tagArray.io.w.req.bits.flattened_bitmask.get := VecInit.tabulate(
    ways * (tagBits + 2)
  ) { bit =>
    tagArray.io.w.req.bits.waymask.get(bit / (tagBits + 2)) &&
      tagArray.io.w.req.bits.bitmask.get(bit % (tagBits + 2))
  }.asUInt

  for (bank <- 0 until bankCount) {
    val refillDataRead = refillState === victimReadIssue
    val refillDataWrite = refillState === install
    val hitDataWrite = s2WritesMem && s2DataBank === bank.U

    dataBanks(bank).io.r.req.valid := refillDataRead || s0SramRead
    dataBanks(bank).io.r.req.bits.setIdx := Mux(
      refillDataRead,
      refillDataRow,
      s0DataRowByBank(bank)
    )
    dataBanks(bank).io.w.req.valid := refillDataWrite || hitDataWrite
    dataBanks(bank).io.w.req.bits.setIdx := Mux(
      refillDataWrite,
      refillDataRow,
      s2DataRow
    )
    dataBanks(bank).io.w.req.bits.data(0) := Mux(
      refillDataWrite,
      lineBuffer(refillBufferIndexByBank(bank)),
      s2NewWord
    )
  }

  assert(!(tagArray.io.r.req.valid && tagArray.io.w.req.valid), "tag SRAM has one port")

  private val s2DataWriteReady = Mux1H(
    UIntToOH(s2DataBank, bankCount),
    VecInit(dataBanks.map(_.io.w.req.ready))
  )
  when(s2WritesMem) {
    assert(tagArray.io.w.req.ready && s2DataWriteReady, "hit write SRAM ports must be ready")
  }
  when(flushTagWrite) {
    assert(tagArray.io.w.req.ready, "flush tag write must be ready")
  }

  // --------------------------------------------------------------------------
  // Memory AXI used only by the refill FSM.
  // --------------------------------------------------------------------------
  private val victimCacheAddress = Cat(
    victimTag,
    activeSet,
    0.U(cacheParams.lineOffsetBits.W)
  )
  private def memoryAddress(address: UInt): UInt =
    if (memoryAxiParams.addrBits == protocolParams.addressBits) address
    else Cat(0.U((memoryAxiParams.addrBits - protocolParams.addressBits).W), address)

  private val writebackAddressValue = memoryAddress(victimCacheAddress)
  private val refillAddressValue = memoryAddress(activeLineAddress)

  io.m_axi.aw.valid := refillState === writeback && !writebackAddressDone
  io.m_axi.aw.bits.id := 0.U
  io.m_axi.aw.bits.addr := writebackAddressValue
  io.m_axi.aw.bits.len := (lineBeatCount - 1).U
  io.m_axi.aw.bits.size := memoryBeatSize.U
  io.m_axi.aw.bits.burst := 1.U
  io.m_axi.aw.bits.lock := 0.U
  io.m_axi.aw.bits.cache := 0.U
  io.m_axi.aw.bits.prot := 0.U
  io.m_axi.aw.bits.qos := 0.U
  io.m_axi.aw.bits.region := 0.U
  io.m_axi.aw.bits.user := 0.U
  io.m_axi.aw.bits.atop := 0.U

  private val writebackWords = VecInit.tabulate(memoryBeatWords) { lane =>
    val bufferIndex =
      ((memoryBeatIndex * memoryBeatWords.U) + lane.U)(lineWordCounterBits - 1, 0)
    lineBuffer(bufferIndex)
  }
  io.m_axi.w.valid := refillState === writeback && !writebackDataDone
  io.m_axi.w.bits.data := Cat(writebackWords.reverse)
  io.m_axi.w.bits.strb := Fill(memoryBeatBytes, true.B)
  io.m_axi.w.bits.last := writebackLastBeat
  io.m_axi.w.bits.user := 0.U
  io.m_axi.w.bits.poison := 0.U
  io.m_axi.b.ready := refillState === writebackResponse

  io.m_axi.ar.valid := refillState === refillAddress
  io.m_axi.ar.bits.id := 0.U
  io.m_axi.ar.bits.addr := refillAddressValue
  io.m_axi.ar.bits.len := (lineBeatCount - 1).U
  io.m_axi.ar.bits.size := memoryBeatSize.U
  io.m_axi.ar.bits.burst := 1.U
  io.m_axi.ar.bits.lock := 0.U
  io.m_axi.ar.bits.cache := 0.U
  io.m_axi.ar.bits.prot := 0.U
  io.m_axi.ar.bits.qos := 0.U
  io.m_axi.ar.bits.region := 0.U
  io.m_axi.ar.bits.user := 0.U
  io.m_axi.r.ready := refillState === refillData

  // --------------------------------------------------------------------------
  // Ordered response FIFO and credit accounting.
  // --------------------------------------------------------------------------
  private val responsePush = s2Responds
  responseQueue.io.enq.valid := responsePush
  responseQueue.io.enq.bits.data := s2OldData
  responseQueue.io.enq.bits.completion := AtomicCacheCompletion.Success

  when(responsePush) {
    assert(responseQueue.io.enq.ready, "reserved response queue entry is unavailable")
  }

  switch(Cat(externalLaunch, responsePop)) {
    is("b10".U) { responseCredits := responseCredits - 1.U }
    is("b01".U) { responseCredits := responseCredits + 1.U }
  }

  when(refillState === flushComplete) {
    refillState := Mux(refillAny, drain, idle)
  }

  io.idle :=
    !s1Valid &&
      !s2Valid &&
      !replayValid &&
      refillState === idle &&
      !responseQueue.io.deq.valid
}
