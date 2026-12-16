package com.bi1kbu.qsl.eqsl.qrz;

/** Contact candidates from one authenticated QRZ lookup, awaiting human address review. */
record QrzLookup(QrzEmailCandidates candidates, QrzProfileDetails profile) { }
