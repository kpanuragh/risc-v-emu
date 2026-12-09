#pragma once
static inline int isdigit(int c){return c>=0x30&&c<=0x39;}
static inline int isspace(int c){return c==32||(c>=9&&c<=13);}
